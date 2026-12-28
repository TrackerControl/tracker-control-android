/*
    This file is part of NetGuard.

    NetGuard is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    NetGuard is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with NetGuard.  If not, see <http://www.gnu.org/licenses/>.

    Copyright 2015-2019 by Marcel Bokhorst (M66B)
*/

#include "netguard.h"
#include "dns_frame.h"

extern char socks5_addr[INET6_ADDRSTRLEN + 1];
extern int socks5_port;
extern char socks5_username[127 + 1];
extern char socks5_password[127 + 1];

extern FILE *pcap_file;

static void normalize_tcp_queue(struct tcp_session *cur);
static int trim_tcp_queue_to_fin(struct tcp_session *cur);
static void free_tcp_segment(struct segment *s);

static int tcp_state_can_forward(const struct tcp_session *cur) {
    return cur->state == TCP_ESTABLISHED || cur->state == TCP_CLOSE_WAIT ||
           cur->state == TCP_FIN_WAIT1 || cur->state == TCP_FIN_WAIT2 ||
           cur->state == TCP_LAST_ACK;
}

int tcp_window_probe_delay(struct tcp_session *cur, long long now,
                           int window_open, int *send_probe) {
    if (send_probe != NULL)
        *send_probe = 0;

    if (window_open || cur->upstream_read_eof) {
        cur->window_probe_delay = 0;
        cur->window_probe_deadline = 0;
        return 0;
    }

    if (cur->window_probe_delay == 0) {
        cur->window_probe_delay = EPOLL_MIN_CHECK;
        cur->window_probe_deadline = now + EPOLL_MIN_CHECK;
    }

    if (now >= cur->window_probe_deadline) {
        if (send_probe != NULL)
            *send_probe = 1;
        if (cur->window_probe_delay < TCP_WINDOW_PROBE_MAX) {
            cur->window_probe_delay *= 2;
            if (cur->window_probe_delay > TCP_WINDOW_PROBE_MAX)
                cur->window_probe_delay = TCP_WINDOW_PROBE_MAX;
        }
        cur->window_probe_deadline = now + cur->window_probe_delay;
    }

    long long remaining = cur->window_probe_deadline - now;
    return remaining > 0 ? (remaining > TCP_WINDOW_PROBE_MAX
                                    ? TCP_WINDOW_PROBE_MAX
                                    : (int) remaining)
                         : 0;
}

/* Release the upstream socket once neither direction can carry another byte:
 * the client's FIN has been consumed (its write half is shut down and nothing
 * is queued) and the peer has sent EOF.  A fully closed socket left in the
 * epoll set reports EPOLLHUP, which is delivered whether or not it was
 * requested, so every epoll_wait() would return immediately and spin the
 * event loop until the session is reaped — up to TCP_CLOSE_TIMEOUT seconds
 * when the client never acknowledges our FIN.  Closing the descriptor removes
 * it from the set; the session itself lives on until check_tcp_session()
 * accounts and reaps it. */
static void release_finished_upstream(struct ng_session *s, const char *session) {
    struct tcp_session *cur = &s->tcp;
    if (s->socket < 0 || !cur->upstream_read_eof || !cur->client_fin_consumed ||
        cur->forward != NULL)
        return;

    if (close(s->socket))
        log_android(ANDROID_LOG_ERROR, "%s close error %d: %s",
                    session, errno, strerror(errno));
    else
        log_android(ANDROID_LOG_WARN, "%s upstream socket finished", session);
    s->socket = -1;
}

static int consume_client_fin(const struct arguments *args,
                               struct ng_session *s, const char *session) {
    struct tcp_session *cur = &s->tcp;
    if (!cur->client_fin_seen || cur->client_fin_consumed)
        return 0;
    if (compare_u32(cur->remote_seq, cur->client_fin_seq) != 0 ||
        cur->forward != NULL)
        return 0;

    if (!cur->upstream_write_shutdown) {
        // Record the attempt before calling into libc so a failed shutdown
        // cannot be retried by the next epoll tick.
        cur->upstream_write_shutdown = 1;
        if (s->socket < 0 || shutdown(s->socket, SHUT_WR) < 0) {
            log_android(ANDROID_LOG_ERROR, "%s shutdown write error %d: %s",
                        session, errno, strerror(errno));
            write_rst(args, cur);
            return -1;
        }
    }

    cur->remote_seq++;
    cur->client_fin_consumed = 1;
    cur->window_probe_delay = 0;
    cur->window_probe_deadline = 0;

    if (cur->upstream_read_eof && cur->server_fin_sent)
        cur->state = cur->server_fin_acked ? TCP_CLOSING : TCP_FIN_WAIT1;
    else
        cur->state = TCP_CLOSE_WAIT;

    log_android(ANDROID_LOG_WARN, "%s consumed client FIN", session);
    release_finished_upstream(s, session);
    return 1;
}

static int send_server_fin(const struct arguments *args,
                           struct ng_session *s, const char *session) {
    struct tcp_session *cur = &s->tcp;
    if (cur->server_fin_sent)
        return 0;

    if (write_fin_ack(args, cur) < 0)
        return -1;

    cur->server_fin_sent = 1;
    cur->local_seq++; // local FIN
    cur->state = cur->client_fin_consumed ? TCP_LAST_ACK : TCP_FIN_WAIT1;
    log_android(ANDROID_LOG_WARN, "%s FIN sent", session);
    return 1;
}

static int mark_upstream_eof(const struct arguments *args,
                             struct ng_session *s, const char *session) {
    struct tcp_session *cur = &s->tcp;
    if (cur->upstream_read_eof)
        return 0;

    cur->upstream_read_eof = 1;
    cur->upstream_hup_pending = 0;
    cur->window_probe_delay = 0;
    cur->window_probe_deadline = 0;
    log_android(ANDROID_LOG_WARN, "%s recv eof", session);
    int sent = send_server_fin(args, s, session);
    release_finished_upstream(s, session);
    return sent < 0 ? -1 : 1;
}

void clear_tcp_data(struct tcp_session *cur) {
    dns_frame_reset(&cur->dns_stream);
    struct segment *s = cur->forward;
    while (s != NULL) {
        struct segment *p = s;
        s = s->next;
        ng_free(p->data, __FILE__, __LINE__);
        ng_free(p, __FILE__, __LINE__);
    }
    cur->forward = NULL;
    if (cur->tls_data != NULL) {
        ng_free(cur->tls_data, __FILE__, __LINE__);
        cur->tls_data = NULL;
        cur->tls_len = 0;
    }
    memset(cur->socks5_rx, 0, sizeof(cur->socks5_rx));
    cur->socks5_rx_len = 0;
    memset(cur->socks5_tx, 0, sizeof(cur->socks5_tx));
    cur->socks5_tx_len = 0;
    cur->socks5_tx_sent = 0;
}

int get_tcp_timeout(const struct tcp_session *t, int sessions, int maxsessions) {
    int timeout;
    if (t->state == TCP_LISTEN || t->state == TCP_SYN_RECV)
        timeout = TCP_INIT_TIMEOUT;
    else if (t->state == TCP_ESTABLISHED)
        timeout = TCP_IDLE_TIMEOUT;
    else
        timeout = TCP_CLOSE_TIMEOUT;

    int scale = 100 - sessions * 100 / maxsessions;
    timeout = timeout * scale / 100;

    return timeout;
}

int check_tcp_session(const struct arguments *args, struct ng_session *s,
                      int sessions, int maxsessions) {
    time_t now = time(NULL);

    char source[INET6_ADDRSTRLEN + 1];
    char dest[INET6_ADDRSTRLEN + 1];
    if (s->tcp.version == 4) {
        inet_ntop(AF_INET, &s->tcp.saddr.ip4, source, sizeof(source));
        inet_ntop(AF_INET, &s->tcp.daddr.ip4, dest, sizeof(dest));
    } else {
        inet_ntop(AF_INET6, &s->tcp.saddr.ip6, source, sizeof(source));
        inet_ntop(AF_INET6, &s->tcp.daddr.ip6, dest, sizeof(dest));
    }

    char session[250];
    sprintf(session, "TCP socket from %s/%u to %s/%u %s socket %d",
            source, ntohs(s->tcp.source), dest, ntohs(s->tcp.dest),
            strstate(s->tcp.state), s->socket);

    int timeout = get_tcp_timeout(&s->tcp, sessions, maxsessions);

    // Check session timeout
    if (s->tcp.state != TCP_CLOSING && s->tcp.state != TCP_CLOSE &&
        s->tcp.time + timeout < now) {
        log_android(ANDROID_LOG_WARN, "%s idle %d/%d sec ", session, now - s->tcp.time,
                    timeout);
        if (s->tcp.state == TCP_LISTEN)
            s->tcp.state = TCP_CLOSING;
        else
            write_rst(args, &s->tcp);
    }

    // Check closing sessions
    if (s->tcp.state == TCP_CLOSING) {
        // eof closes socket
        if (s->socket >= 0) {
            if (close(s->socket))
                log_android(ANDROID_LOG_ERROR, "%s close error %d: %s",
                            session, errno, strerror(errno));
            else
                log_android(ANDROID_LOG_WARN, "%s close", session);
            s->socket = -1;
        }

        s->tcp.time = time(NULL);
        s->tcp.state = TCP_CLOSE;
        clear_tcp_data(&s->tcp);
    }

    if ((s->tcp.state == TCP_CLOSING || s->tcp.state == TCP_CLOSE) &&
        (s->tcp.sent || s->tcp.received)) {
        account_usage(args, s->tcp.version, IPPROTO_TCP,
                      dest, ntohs(s->tcp.dest), s->tcp.uid, s->tcp.sent, s->tcp.received);
        s->tcp.sent = 0;
        s->tcp.received = 0;
    }

    // Cleanup lingering sessions
    if (s->tcp.state == TCP_CLOSE && s->tcp.time + TCP_KEEP_TIMEOUT < now)
        return 1;

    return 0;
}

int monitor_tcp_session(const struct arguments *args, struct ng_session *s, int epoll_fd) {
    unsigned int events = EPOLLERR;
    int probe_timeout = 0;

    if (s->tcp.state == TCP_LISTEN) {
        // Check for connected = writable
        if (s->tcp.socks5 == SOCKS5_NONE)
            events = events | EPOLLOUT;
        else if (s->tcp.socks5_tx_len == 0 ||
                 s->tcp.socks5_tx_sent < s->tcp.socks5_tx_len)
            events = events | EPOLLOUT;
        else
            events = events | EPOLLIN;
    } else if (tcp_state_can_forward(&s->tcp)) {

        // Check for incoming data
        uint32_t send_window = get_send_window(&s->tcp);
        if (!s->tcp.upstream_read_eof && send_window > 0)
            events = events | EPOLLIN;
        // HUP is level-triggered and is reported even when not requested. If
        // unread bytes remain behind a closed app window, arm the descriptor
        // once and leave it dormant until a window update adds EPOLLIN.
        if (s->tcp.upstream_hup_pending)
            events = events | EPOLLONESHOT;

        int send_probe = 0;
        probe_timeout = tcp_window_probe_delay(&s->tcp, get_ms(),
                                               send_window > 0, &send_probe);
        if (send_probe) {
            log_android(ANDROID_LOG_WARN, "Sending keep alive to update send window");
            s->tcp.remote_seq--;
            write_ack(args, &s->tcp);
            s->tcp.remote_seq++;
        }

        // Check for outgoing data
        if (s->tcp.forward != NULL) {
            normalize_tcp_queue(&s->tcp);
            if (s->tcp.forward->seq == s->tcp.remote_seq &&
                s->tcp.forward->len > s->tcp.forward->sent)
                events = events | EPOLLOUT;
        }
    }

    if (events != s->ev.events) {
        s->ev.events = events;
        if (epoll_ctl(epoll_fd, EPOLL_CTL_MOD, s->socket, &s->ev)) {
            s->tcp.state = TCP_CLOSING;
            log_android(ANDROID_LOG_ERROR, "epoll mod tcp error %d: %s", errno, strerror(errno));
        } else
            log_android(ANDROID_LOG_DEBUG, "epoll mod tcp socket %d in %d out %d",
                        s->socket, (events & EPOLLIN) != 0, (events & EPOLLOUT) != 0);
    }

    return probe_timeout;
}

uint32_t get_send_window(const struct tcp_session *cur) {
    uint32_t behind = cur->local_seq - cur->acked;
    behind += (cur->unconfirmed + 1) * 40; // Maximum header size

    uint32_t total = (behind < cur->send_window ? cur->send_window - behind : 0);

    log_android(ANDROID_LOG_DEBUG, "Send window behind %u window %u total %u",
                behind, cur->send_window, total);

    return total;
}

uint32_t get_receive_buffer(const struct ng_session *cur) {
    if (cur->socket < 0)
        return 0;

    // Get send buffer size
    // /proc/sys/net/core/wmem_default
    int sendbuf = 0;
    int sendbufsize = sizeof(sendbuf);
    if (getsockopt(cur->socket, SOL_SOCKET, SO_SNDBUF, &sendbuf, (socklen_t *) &sendbufsize) < 0)
        log_android(ANDROID_LOG_WARN, "getsockopt SO_RCVBUF %d: %s", errno, strerror(errno));

    if (sendbuf == 0)
        sendbuf = SEND_BUF_DEFAULT;

    // Get unsent data size
    int unsent = 0;
    if (ioctl(cur->socket, SIOCOUTQ, &unsent))
        log_android(ANDROID_LOG_WARN, "ioctl SIOCOUTQ %d: %s", errno, strerror(errno));

    uint32_t total = (uint32_t) (unsent < sendbuf ? sendbuf - unsent : 0);

    log_android(ANDROID_LOG_DEBUG, "Send buffer %u unsent %u total %u",
                sendbuf, unsent, total);

    return total;
}

uint32_t get_receive_window(const struct ng_session *cur) {
    // Get data to forward size
    uint32_t toforward = 0;
    struct segment *q = cur->tcp.forward;
    while (q != NULL) {
        toforward += (q->len - q->sent);
        q = q->next;
    }

    uint32_t window = get_receive_buffer(cur);

    uint32_t max = ((uint32_t) 0xFFFF) << cur->tcp.recv_scale;
    if (window > max) {
        log_android(ANDROID_LOG_DEBUG, "Receive window %u > max %u", window, max);
        window = max;
    }

    uint32_t total = (toforward < window ? window - toforward : 0);

    log_android(ANDROID_LOG_DEBUG, "Receive window toforward %u window %u total %u",
                toforward, window, total);

    return total;
}

// Context threaded through dns_frame_process_stream() to the DNS parser.
struct dns_stream_parse_ctx {
    const struct arguments *args;
    const struct ng_session *s;
};

// Adapter matching dns_frame_parse_fn: complete frames use
// parse_dns_response() and may shrink; partial frames use the in-place path
// and report whether their later continuation bytes must be blanked.
// Replay parses only a private copy; its result cannot rewrite forwarded bytes.
static size_t tcp_dns_parse_frame(void *ctx, uint8_t *data, size_t dlen,
                                  enum dns_frame_parse_mode mode, int *blank_rest) {
    struct dns_stream_parse_ctx *pctx = (struct dns_stream_parse_ctx *) ctx;
    if (mode == DNS_FRAME_REPLAY) {
        record_dns_response(pctx->args, data, dlen);
        return dlen;
    }
    if (mode == DNS_FRAME_PARTIAL) {
        int blanked = 0;
        parse_dns_partial_response(pctx->args, pctx->s, data, &dlen, &blanked);
        *blank_rest = blanked;
        return dlen;
    }

    size_t len = dlen;
    parse_dns_response(pctx->args, pctx->s, data, &len);
    return len;
}

static void reset_socks5_exchange(struct tcp_session *tcp) {
    memset(tcp->socks5_rx, 0, sizeof(tcp->socks5_rx));
    tcp->socks5_rx_len = 0;
    memset(tcp->socks5_tx, 0, sizeof(tcp->socks5_tx));
    tcp->socks5_tx_len = 0;
    tcp->socks5_tx_sent = 0;
}

static int prepare_socks5_request(struct tcp_session *tcp) {
    if (tcp->socks5_tx_len > 0)
        return 0;

    if (tcp->socks5 == SOCKS5_HELLO) {
        static const uint8_t hello[] = {5, 2, 0, 2};
        memcpy(tcp->socks5_tx, hello, sizeof(hello));
        tcp->socks5_tx_len = sizeof(hello);
    } else if (tcp->socks5 == SOCKS5_AUTH) {
        size_t ulen = strlen(socks5_username);
        size_t plen = strlen(socks5_password);
        size_t len = 3 + ulen + plen;
        if (ulen > UINT8_MAX || plen > UINT8_MAX ||
            len > sizeof(tcp->socks5_tx))
            return -1;

        tcp->socks5_tx[0] = 1;
        tcp->socks5_tx[1] = (uint8_t) ulen;
        memcpy(tcp->socks5_tx + 2, socks5_username, ulen);
        tcp->socks5_tx[2 + ulen] = (uint8_t) plen;
        memcpy(tcp->socks5_tx + 3 + ulen, socks5_password, plen);
        tcp->socks5_tx_len = (uint16_t) len;
    } else if (tcp->socks5 == SOCKS5_CONNECT) {
        tcp->socks5_tx[0] = 5;
        tcp->socks5_tx[1] = 1;
        tcp->socks5_tx[2] = 0;
        tcp->socks5_tx[3] = (uint8_t) (tcp->version == 4 ? 1 : 4);
        if (tcp->version == 4) {
            memcpy(tcp->socks5_tx + 4, &tcp->daddr.ip4, 4);
            memcpy(tcp->socks5_tx + 8, &tcp->dest, sizeof(tcp->dest));
            tcp->socks5_tx_len = 10;
        } else {
            memcpy(tcp->socks5_tx + 4, &tcp->daddr.ip6, 16);
            memcpy(tcp->socks5_tx + 20, &tcp->dest, sizeof(tcp->dest));
            tcp->socks5_tx_len = 22;
        }
    }

    return 0;
}

static ssize_t get_socks5_response_length(const struct tcp_session *tcp) {
    if (tcp->socks5 == SOCKS5_HELLO || tcp->socks5 == SOCKS5_AUTH)
        return 2;
    if (tcp->socks5 != SOCKS5_CONNECT)
        return -1;

    if (tcp->socks5_rx_len < 4)
        return 4;
    if (tcp->socks5_rx[0] != 5 || tcp->socks5_rx[2] != 0)
        return -1;

    switch (tcp->socks5_rx[3]) {
        case 1:
            return 10;
        case 4:
            return 22;
        case 3:
            if (tcp->socks5_rx_len < 5)
                return 5;
            return 7 + tcp->socks5_rx[4];
        default:
            return -1;
    }
}

// Returns 1 after a complete successful response, 0 while incomplete and -1
// for a complete or prefix-level protocol error.
static int consume_socks5_response(struct tcp_session *tcp) {
    ssize_t expected = get_socks5_response_length(tcp);
    if (expected < 0)
        return -1;
    if (tcp->socks5_rx_len < (size_t) expected)
        return 0;
    if (tcp->socks5_rx_len != (size_t) expected)
        return -1;

    uint8_t next;
    if (tcp->socks5 == SOCKS5_HELLO) {
        if (tcp->socks5_rx[0] != 5)
            return -1;
        if (tcp->socks5_rx[1] == 0)
            next = SOCKS5_CONNECT;
        else if (tcp->socks5_rx[1] == 2)
            next = SOCKS5_AUTH;
        else
            return -1;
    } else if (tcp->socks5 == SOCKS5_AUTH) {
        if ((tcp->socks5_rx[0] != 1 && tcp->socks5_rx[0] != 5) ||
            tcp->socks5_rx[1] != 0)
            return -1;
        next = SOCKS5_CONNECT;
    } else if (tcp->socks5 == SOCKS5_CONNECT) {
        if (tcp->socks5_rx[1] != 0)
            return -1;
        next = SOCKS5_CONNECTED;
    } else {
        return -1;
    }

    reset_socks5_exchange(tcp);
    tcp->socks5 = next;
    return 1;
}

static int send_socks5_request(struct ng_session *s, const char *session) {
    if (prepare_socks5_request(&s->tcp) < 0)
        return -1;
    if (s->tcp.socks5_tx_len == 0 ||
        s->tcp.socks5_tx_sent >= s->tcp.socks5_tx_len)
        return 0;

    size_t remaining = s->tcp.socks5_tx_len - s->tcp.socks5_tx_sent;
    ssize_t sent = send(s->socket,
                        s->tcp.socks5_tx + s->tcp.socks5_tx_sent,
                        remaining, MSG_NOSIGNAL);
    if (sent > 0) {
        s->tcp.socks5_tx_sent += (uint16_t) sent;
        log_android(ANDROID_LOG_DEBUG, "%s sent SOCKS5 state %u bytes %u/%u",
                    session, s->tcp.socks5, s->tcp.socks5_tx_sent,
                    s->tcp.socks5_tx_len);
        if (s->tcp.socks5_tx_sent == s->tcp.socks5_tx_len)
            memset(s->tcp.socks5_tx, 0, sizeof(s->tcp.socks5_tx));
        return 0;
    }
    if (sent < 0 && errno != EINTR && errno != EAGAIN && errno != EWOULDBLOCK)
        return -1;
    return 0;
}

void check_tcp_socket(const struct arguments *args,
                      const struct epoll_event *ev,
                      const int epoll_fd) {
    struct ng_session *s = (struct ng_session *) ev->data.ptr;

    int oldstate = s->tcp.state;
    uint32_t oldlocal = s->tcp.local_seq;
    uint32_t oldremote = s->tcp.remote_seq;

    char source[INET6_ADDRSTRLEN + 1];
    char dest[INET6_ADDRSTRLEN + 1];
    if (s->tcp.version == 4) {
        inet_ntop(AF_INET, &s->tcp.saddr.ip4, source, sizeof(source));
        inet_ntop(AF_INET, &s->tcp.daddr.ip4, dest, sizeof(dest));
    } else {
        inet_ntop(AF_INET6, &s->tcp.saddr.ip6, source, sizeof(source));
        inet_ntop(AF_INET6, &s->tcp.daddr.ip6, dest, sizeof(dest));
    }
    char session[250];
    sprintf(session, "TCP socket from %s/%u to %s/%u %s loc %u rem %u",
            source, ntohs(s->tcp.source), dest, ntohs(s->tcp.dest),
            strstate(s->tcp.state),
            s->tcp.local_seq - s->tcp.local_start,
            s->tcp.remote_seq - s->tcp.remote_start);

    // Check socket error
    if (ev->events & EPOLLERR) {
        s->tcp.time = time(NULL);

        int serr = 0;
        socklen_t optlen = sizeof(int);
        int err = getsockopt(s->socket, SOL_SOCKET, SO_ERROR, &serr, &optlen);
        if (err < 0)
            log_android(ANDROID_LOG_ERROR, "%s getsockopt error %d: %s",
                        session, errno, strerror(errno));
        else if (serr)
            log_android(ANDROID_LOG_ERROR, "%s SO_ERROR %d: %s",
                        session, serr, strerror(serr));

        write_rst(args, &s->tcp);

        // Connection refused
        if (0)
            if (err >= 0 && (serr == ECONNREFUSED || serr == EHOSTUNREACH)) {
                struct icmp icmp;
                memset(&icmp, 0, sizeof(struct icmp));
                icmp.icmp_type = ICMP_UNREACH;
                if (serr == ECONNREFUSED)
                    icmp.icmp_code = ICMP_UNREACH_PORT;
                else
                    icmp.icmp_code = ICMP_UNREACH_HOST;
                icmp.icmp_cksum = 0;
                icmp.icmp_cksum = ~calc_checksum(0, (const uint8_t *) &icmp, 4);

                struct icmp_session sicmp;
                memset(&sicmp, 0, sizeof(struct icmp_session));
                sicmp.version = s->tcp.version;
                if (s->tcp.version == 4) {
                    sicmp.saddr.ip4 = (__be32) s->tcp.saddr.ip4;
                    sicmp.daddr.ip4 = (__be32) s->tcp.daddr.ip4;
                } else {
                    memcpy(&sicmp.saddr.ip6, &s->tcp.saddr.ip6, 16);
                    memcpy(&sicmp.daddr.ip6, &s->tcp.daddr.ip6, 16);
                }

                write_icmp(args, &sicmp, (uint8_t *) &icmp, 8);
            }
    } else {
        // Assume socket okay
        if (s->tcp.state == TCP_LISTEN) {
            // Check socket connect
            if (s->tcp.socks5 == SOCKS5_NONE) {
                if (ev->events & EPOLLOUT) {
                    log_android(ANDROID_LOG_INFO, "%s connected", session);

                    // https://tools.ietf.org/html/rfc1928
                    // https://tools.ietf.org/html/rfc1929
                    // https://en.wikipedia.org/wiki/SOCKS#SOCKS5
                    if (s->tcp.use_socks5)
                        s->tcp.socks5 = SOCKS5_HELLO;
                    else
                        s->tcp.socks5 = SOCKS5_CONNECTED;
                }
            } else {
                if ((ev->events & EPOLLIN) &&
                    s->tcp.socks5_tx_len > 0 &&
                    s->tcp.socks5_tx_sent == s->tcp.socks5_tx_len) {
                    ssize_t expected = get_socks5_response_length(&s->tcp);
                    if (expected < 0 ||
                        (size_t) expected > sizeof(s->tcp.socks5_rx) ||
                        s->tcp.socks5_rx_len > (size_t) expected) {
                        log_android(ANDROID_LOG_ERROR,
                                    "%s invalid SOCKS5 state %u response",
                                    session, s->tcp.socks5);
                        s->tcp.socks5 = 0;
                        write_rst(args, &s->tcp);
                        expected = -1;
                    }

                    ssize_t bytes = -1;
                    if (expected >= 0) {
                        size_t wanted = (size_t) expected - s->tcp.socks5_rx_len;
                        bytes = recv(s->socket,
                                     s->tcp.socks5_rx + s->tcp.socks5_rx_len,
                                     wanted, 0);
                    }
                    if (bytes < 0) {
                        if (expected >= 0 && errno != EINTR && errno != EAGAIN &&
                            errno != EWOULDBLOCK) {
                            log_android(ANDROID_LOG_ERROR,
                                        "%s recv SOCKS5 error %d: %s",
                                        session, errno, strerror(errno));
                            s->tcp.socks5 = 0;
                            write_rst(args, &s->tcp);
                        }
                    } else if (bytes == 0) {
                        log_android(ANDROID_LOG_ERROR, "%s SOCKS5 closed", session);
                        s->tcp.socks5 = 0;
                        write_rst(args, &s->tcp);
                    } else {
                        s->tcp.socks5_rx_len += (uint16_t) bytes;
                        log_android(ANDROID_LOG_DEBUG,
                                    "%s recv SOCKS5 state %u bytes %u",
                                    session, s->tcp.socks5,
                                    s->tcp.socks5_rx_len);
                        int consumed = consume_socks5_response(&s->tcp);
                        if (consumed < 0) {
                            uint8_t status = s->tcp.socks5_rx_len > 1
                                             ? s->tcp.socks5_rx[1] : 0xFF;
                            log_android(ANDROID_LOG_ERROR,
                                        "%s SOCKS5 state %u error %u",
                                        session, s->tcp.socks5, status);
                            s->tcp.socks5 = 0;
                            write_rst(args, &s->tcp);
                        } else if (consumed > 0) {
                            log_android(ANDROID_LOG_INFO,
                                        "%s SOCKS5 advanced to state %u",
                                        session, s->tcp.socks5);
                        }
                    }
                }
            }

            if (s->tcp.socks5 == SOCKS5_HELLO ||
                s->tcp.socks5 == SOCKS5_AUTH ||
                s->tcp.socks5 == SOCKS5_CONNECT) {
                if (send_socks5_request(s, session) < 0) {
                    log_android(ANDROID_LOG_ERROR,
                                "%s send SOCKS5 state %u error %d: %s",
                                session, s->tcp.socks5, errno, strerror(errno));
                    s->tcp.socks5 = 0;
                    write_rst(args, &s->tcp);
                }
            } else if (s->tcp.socks5 == SOCKS5_CONNECTED) {
                s->tcp.remote_seq++; // remote SYN
                if (write_syn_ack(args, &s->tcp) >= 0) {
                    s->tcp.time = time(NULL);
                    s->tcp.local_seq++; // local SYN
                    s->tcp.state = TCP_SYN_RECV;
                }
            }
        } else {

            // Always forward data
            int fwd = 0;
            if (ev->events & EPOLLOUT) {
                // Forward data
                normalize_tcp_queue(&s->tcp);
                uint32_t buffer_size = get_receive_buffer(s);
                while (s->tcp.forward != NULL &&
                       s->tcp.forward->seq == s->tcp.remote_seq &&
                       s->tcp.forward->len > s->tcp.forward->sent &&
                       buffer_size > 0) {
                    log_android(ANDROID_LOG_DEBUG, "%s fwd %u...%u sent %u",
                                session,
                                s->tcp.forward->seq - s->tcp.remote_start,
                                s->tcp.forward->seq + s->tcp.forward->len - s->tcp.remote_start,
                                s->tcp.forward->sent);

                    size_t remaining = s->tcp.forward->len - s->tcp.forward->sent;
                    size_t to_send = remaining < buffer_size ? remaining : buffer_size;
                    ssize_t sent = send(s->socket,
                                        s->tcp.forward->data + s->tcp.forward->sent,
                                        to_send,
                                        (unsigned int) (MSG_NOSIGNAL | (s->tcp.forward->psh
                                                                        ? 0
                                                                        : MSG_MORE)));
                    if (sent < 0) {
                        log_android(ANDROID_LOG_ERROR, "%s send error %d: %s",
                                    session, errno, strerror(errno));
                        if (errno == EINTR || errno == EAGAIN) {
                            // Retry later
                            break;
                        } else {
                            write_rst(args, &s->tcp);
                            break;
                        }
                    } else {
                        fwd = 1;
                        buffer_size -= (uint32_t) sent;
                        s->tcp.sent += sent;
                        s->tcp.forward->sent += sent;

                        if (s->tcp.forward->len == s->tcp.forward->sent) {
                            s->tcp.remote_seq = s->tcp.forward->seq + s->tcp.forward->sent;

                            struct segment *p = s->tcp.forward;
                            s->tcp.forward = s->tcp.forward->next;
                            ng_free(p->data, __FILE__, __LINE__);
                            ng_free(p, __FILE__, __LINE__);
                        } else {
                            log_android(ANDROID_LOG_WARN,
                                        "%s partial send %u/%u",
                                        session, s->tcp.forward->sent, s->tcp.forward->len);
                            break;
                        }
                    }
                }

                // Log data buffered
                struct segment *seg = s->tcp.forward;
                while (seg != NULL) {
                    log_android(ANDROID_LOG_WARN, "%s queued %u...%u sent %u",
                                session,
                                seg->seq - s->tcp.remote_start,
                                seg->seq + seg->len - s->tcp.remote_start,
                                seg->sent);
                    seg = seg->next;
                }
            }

            // Get receive window
            uint32_t window = get_receive_window(s);
            uint32_t prev = s->tcp.recv_window;
            s->tcp.recv_window = window;
            if ((prev == 0 && window > 0) || (prev > 0 && window == 0))
                log_android(ANDROID_LOG_WARN, "%s recv window %u > %u",
                            session, prev, window);

            // Acknowledge forwarded data and consume a queued client FIN only
            // after every preceding byte has reached the upstream socket.
            int fin_consumed = consume_client_fin(args, s, session);
            if (fin_consumed < 0)
                fwd = 0;
            if (fwd || fin_consumed > 0 || (prev == 0 && window > 0)) {
                if (write_ack(args, &s->tcp) >= 0) {
                    s->tcp.time = time(NULL);
                    if (fin_consumed > 0)
                        s->tcp.client_fin_acked = 1;
                }
            }

            if (tcp_state_can_forward(&s->tcp)) {
                // Check socket read
                // Send window can be changed in the mean time

                uint32_t send_window = get_send_window(&s->tcp);
                if ((ev->events & EPOLLIN) && send_window > 0 &&
                    !s->tcp.upstream_read_eof) {
                    s->tcp.time = time(NULL);

                    uint32_t buffer_size = (send_window > s->tcp.mss
                                            ? s->tcp.mss : send_window);
                    uint8_t *buffer = ng_malloc(buffer_size, "tcp socket");
                    ssize_t bytes = recv(s->socket, buffer, (size_t) buffer_size, 0);
                    if (bytes < 0) {
                        // Socket error
                        log_android(ANDROID_LOG_ERROR, "%s recv error %d: %s",
                                    session, errno, strerror(errno));

                        if (errno != EINTR && errno != EAGAIN)
                            write_rst(args, &s->tcp);
                    } else if (bytes == 0) {
                        if (mark_upstream_eof(args, s, session) < 0)
                            log_android(ANDROID_LOG_ERROR, "%s failed to mark EOF", session);

                    } else {
                        // Socket read data
                        s->tcp.upstream_hup_pending = 0;
                        log_android(ANDROID_LOG_DEBUG, "%s recv bytes %d", session, bytes);
                        s->tcp.received += bytes;

                        // Process DNS response
                        if (ntohs(s->tcp.dest) == 53 && bytes > 0) {
                            // recv() is not aligned to DNS-over-TCP framing, so
                            // walk every frame boundary in this read, carrying
                            // the split-frame cursor across reads. Frames lying
                            // wholly inside this buffer may be shortened (none
                            // of it has been forwarded yet). Split frames stay
                            // aligned and are blanked in place when blocked;
                            // their continuation bytes are blanked as they
                            // pass through, without changing byte counts.
                            struct dns_stream_parse_ctx pctx = {.args = args, .s = s};
                            bytes = (ssize_t) dns_frame_process_stream(
                                    buffer, (size_t) bytes, &s->tcp.dns_stream,
                                    tcp_dns_parse_frame, &pctx);
                        }

                        // Forward to tun
                        if (write_data(args, &s->tcp, buffer, (size_t) bytes) >= 0) {
                            s->tcp.local_seq += bytes;
                            s->tcp.unconfirmed++;
                        }
                    }
                    ng_free(buffer, __FILE__, __LINE__);
                }
            }

#ifdef EPOLLRDHUP
            if ((ev->events & (EPOLLHUP | EPOLLRDHUP)) &&
                !(ev->events & EPOLLIN) && !s->tcp.upstream_read_eof) {
                uint8_t byte;
                ssize_t pending;
                do {
                    pending = recv(s->socket, &byte, sizeof(byte),
                                   MSG_PEEK | MSG_DONTWAIT);
                } while (pending < 0 && errno == EINTR);
                if (pending == 0 ||
                    (pending < 0 && (errno == EAGAIN || errno == EWOULDBLOCK))) {
                    mark_upstream_eof(args, s, session);
                } else if (pending > 0) {
                    s->tcp.upstream_hup_pending = 1;
                } else {
                    log_android(ANDROID_LOG_ERROR, "%s HUP peek error %d: %s",
                                session, errno, strerror(errno));
                    write_rst(args, &s->tcp);
                }
            }
#endif
        }
    }

    if (s->tcp.state != oldstate || s->tcp.local_seq != oldlocal ||
        s->tcp.remote_seq != oldremote)
        log_android(ANDROID_LOG_DEBUG, "%s new state", session);
}

jboolean handle_tcp(const struct arguments *args,
                    const uint8_t *pkt, size_t length,
                    const uint8_t *payload,
                    int uid, int allowed, struct allowed *redirect,
                    const int epoll_fd) {
    // Get headers
    const uint8_t version = (*pkt) >> 4;
    const struct iphdr *ip4 = (struct iphdr *) pkt;
    const struct ip6_hdr *ip6 = (struct ip6_hdr *) pkt;
    const struct tcphdr *tcphdr = (struct tcphdr *) payload;
    const uint8_t tcpoptlen = (uint8_t) ((tcphdr->doff - 5) * 4);
    if (tcphdr->doff < 5 ||
        sizeof(struct tcphdr) + tcpoptlen > (size_t) (length - (payload - pkt))) {
        log_android(ANDROID_LOG_WARN, "TCP invalid data offset");
        return 0;
    }
    const uint8_t *tcpoptions = payload + sizeof(struct tcphdr);
    const uint8_t *data = payload + sizeof(struct tcphdr) + tcpoptlen;
    uint16_t datalen = (uint16_t) (length - (data - pkt));

    // Search session
    struct ng_session *cur = args->ctx->ng_session;
    while (cur != NULL &&
           !(cur->protocol == IPPROTO_TCP &&
             cur->tcp.version == version &&
             cur->tcp.source == tcphdr->source && cur->tcp.dest == tcphdr->dest &&
             (version == 4 ? cur->tcp.saddr.ip4 == ip4->saddr &&
                             cur->tcp.daddr.ip4 == ip4->daddr
                           : memcmp(&cur->tcp.saddr.ip6, &ip6->ip6_src, 16) == 0 &&
                             memcmp(&cur->tcp.daddr.ip6, &ip6->ip6_dst, 16) == 0)))
        cur = cur->next;

    // Prepare logging
    char source[INET6_ADDRSTRLEN + 1];
    char dest[INET6_ADDRSTRLEN + 1];
    if (version == 4) {
        inet_ntop(AF_INET, &ip4->saddr, source, sizeof(source));
        inet_ntop(AF_INET, &ip4->daddr, dest, sizeof(dest));
    } else {
        inet_ntop(AF_INET6, &ip6->ip6_src, source, sizeof(source));
        inet_ntop(AF_INET6, &ip6->ip6_dst, dest, sizeof(dest));
    }

    char flags[10];
    int flen = 0;
    if (tcphdr->syn)
        flags[flen++] = 'S';
    if (tcphdr->ack)
        flags[flen++] = 'A';
    if (tcphdr->psh)
        flags[flen++] = 'P';
    if (tcphdr->fin)
        flags[flen++] = 'F';
    if (tcphdr->rst)
        flags[flen++] = 'R';
    if (tcphdr->urg)
        flags[flen++] = 'U';
    flags[flen] = 0;

    char packet[250];
    sprintf(packet,
            "TCP %s %s/%u > %s/%u seq %u ack %u data %u win %u uid %d",
            flags,
            source, ntohs(tcphdr->source),
            dest, ntohs(tcphdr->dest),
            ntohl(tcphdr->seq) - (cur == NULL ? 0 : cur->tcp.remote_start),
            tcphdr->ack ? ntohl(tcphdr->ack_seq) - (cur == NULL ? 0 : cur->tcp.local_start) : 0,
            datalen, ntohs(tcphdr->window), uid);
    log_android(tcphdr->urg ? ANDROID_LOG_WARN : ANDROID_LOG_DEBUG, packet);

    // Drop URG data
    if (tcphdr->urg)
        return 1;

    // Check session
    if (cur == NULL) {
        if (tcphdr->syn) {
            // Decode options
            // http://www.iana.org/assignments/tcp-parameters/tcp-parameters.xhtml#tcp-parameters-1
            uint16_t mss = get_default_mss(version);
            uint8_t ws = 0;
            int optlen = tcpoptlen;
            uint8_t *options = (uint8_t *) tcpoptions;
            while (optlen > 0) {
                uint8_t kind = *options;
                if (kind == 0) // End of options list
                    break;

                if (kind == 1) {
                    optlen--;
                    options++;
                    continue;
                }

                if (optlen < 2)
                    break;

                uint8_t len = *(options + 1);
                if (len < 2 || len > optlen)
                    break;

                if (kind == 2 && len == 4)
                    mss = ntohs(*((uint16_t *) (options + 2)));

                else if (kind == 3 && len == 3) {
                    ws = *(options + 2);
                    // RFC 7323 §2.3: a Shift.cnt exceeding 14 "MUST" be treated as 14.
                    // ws is later used as a shift amount on a 32-bit value, so an
                    // unclamped peer-supplied value up to 255 would be undefined
                    // behaviour; clamp here so every later use sees the safe value.
                    if (ws > 14) {
                        log_android(ANDROID_LOG_WARN,
                                    "%s clamping oversized window scale %u to 14",
                                    packet, ws);
                        ws = 14;
                    }
                }

                optlen -= len;
                options += len;
            }

            // In tethering compatibility mode, clamp the MSS we use for
            // downstream segmentation into the tun.
            // This bounds the size of the segments we emit toward the peer so
            // they fit constrained paths even though PMTUD ICMP is dropped
            // (#478). Smaller values advertised by the peer remain unchanged.
            if (args->ctx->tcp_mss_clamp && mss > TCP_MSS_CLAMP)
                mss = TCP_MSS_CLAMP;

            log_android(ANDROID_LOG_WARN, "%s new session mss %u ws %u window %u",
                        packet, mss, ws, ntohs(tcphdr->window) << ws);

            // Register session
            struct ng_session *s = ng_malloc(sizeof(struct ng_session), "tcp session");
            s->protocol = IPPROTO_TCP;

            s->tcp.time = time(NULL);
            s->tcp.uid = uid;
            s->tcp.version = version;
            s->tcp.mss = mss;
            s->tcp.recv_scale = ws;
            s->tcp.send_scale = ws;
            s->tcp.send_window = ((uint32_t) ntohs(tcphdr->window)) << s->tcp.send_scale;
            s->tcp.unconfirmed = 0;
            s->tcp.remote_seq = ntohl(tcphdr->seq); // ISN remote
            s->tcp.local_seq = (uint32_t) rand(); // ISN local
            s->tcp.remote_start = s->tcp.remote_seq;
            s->tcp.local_start = s->tcp.local_seq;
            s->tcp.acked = 0;
            s->tcp.last_keep_alive = 0;
            s->tcp.client_fin_seen = 0;
            s->tcp.client_fin_consumed = 0;
            s->tcp.client_fin_acked = 0;
            s->tcp.upstream_write_shutdown = 0;
            s->tcp.upstream_read_eof = 0;
            s->tcp.upstream_hup_pending = 0;
            s->tcp.server_fin_sent = 0;
            s->tcp.server_fin_acked = 0;
            s->tcp.client_fin_seq = 0;
            s->tcp.window_probe_delay = 0;
            s->tcp.window_probe_deadline = 0;
            s->tcp.sent = 0;
            s->tcp.received = 0;

            if (version == 4) {
                s->tcp.saddr.ip4 = (__be32) ip4->saddr;
                s->tcp.daddr.ip4 = (__be32) ip4->daddr;
            } else {
                memcpy(&s->tcp.saddr.ip6, &ip6->ip6_src, 16);
                memcpy(&s->tcp.daddr.ip6, &ip6->ip6_dst, 16);
            }

            s->tcp.source = tcphdr->source;
            s->tcp.dest = tcphdr->dest;
            s->tcp.state = TCP_LISTEN;
            s->tcp.socks5 = SOCKS5_NONE;
            reset_socks5_exchange(&s->tcp);
            s->tcp.forward = NULL;
            s->tcp.checkedHostname = 0;
            s->tcp.tls_data = NULL;
            s->tcp.tls_len = 0;
            memset(&s->tcp.dns_stream, 0, sizeof(s->tcp.dns_stream));
            s->next = NULL;

            if (datalen) {
                log_android(ANDROID_LOG_WARN, "%s SYN data", packet);
                s->tcp.forward = ng_malloc(sizeof(struct segment), "syn segment");
                // The SYN consumes the remote ISN.  The payload therefore
                // starts at ISN+1, even though remote_seq is advanced only
                // once the upstream connection is ready to receive it.
                s->tcp.forward->seq = s->tcp.remote_seq + 1;
                s->tcp.forward->len = datalen;
                s->tcp.forward->sent = 0;
                s->tcp.forward->psh = tcphdr->psh;
                s->tcp.forward->data = ng_malloc(datalen, "syn segment data");
                memcpy(s->tcp.forward->data, data, datalen);
                s->tcp.forward->next = NULL;
            }

            // Open socket
            s->socket = open_tcp_socket(args, &s->tcp, redirect);
            if (s->socket < 0) {
                // Remote might retry. Any segment queued from SYN data above
                // belongs to this session and is freed with it.
                clear_tcp_data(&s->tcp);
                ng_free(s, __FILE__, __LINE__);
                return 0;
            }

            s->tcp.recv_window = get_receive_window(s);

            log_android(ANDROID_LOG_DEBUG, "TCP socket %d lport %d",
                        s->socket, get_local_port(s->socket));

            // Monitor events
            memset(&s->ev, 0, sizeof(struct epoll_event));
            s->ev.events = EPOLLOUT | EPOLLERR;
            s->ev.data.ptr = s;
            if (epoll_ctl(epoll_fd, EPOLL_CTL_ADD, s->socket, &s->ev)) {
                log_android(ANDROID_LOG_ERROR, "epoll add tcp error %d: %s",
                            errno, strerror(errno));
                close(s->socket);
                clear_tcp_data(&s->tcp);
                ng_free(s, __FILE__, __LINE__);
                return 0;
            }

            s->next = args->ctx->ng_session;
            args->ctx->ng_session = s;

            if (!allowed) {
                log_android(ANDROID_LOG_WARN, "%s resetting blocked session", packet);
                write_rst(args, &s->tcp);
            }
        } else {
            log_android(ANDROID_LOG_WARN, "%s unknown session", packet);

            struct tcp_session rst;
            memset(&rst, 0, sizeof(struct tcp_session));
            rst.version = version;
            rst.local_seq = ntohl(tcphdr->ack_seq);
            rst.remote_seq = ntohl(tcphdr->seq) + datalen + (tcphdr->syn || tcphdr->fin ? 1 : 0);

            if (version == 4) {
                rst.saddr.ip4 = (__be32) ip4->saddr;
                rst.daddr.ip4 = (__be32) ip4->daddr;
            } else {
                memcpy(&rst.saddr.ip6, &ip6->ip6_src, 16);
                memcpy(&rst.daddr.ip6, &ip6->ip6_dst, 16);
            }

            rst.source = tcphdr->source;
            rst.dest = tcphdr->dest;

            write_rst(args, &rst);
            return 0;
        }
    } else {
        char session[250];
        sprintf(session,
                "%s %s loc %u rem %u acked %u",
                packet,
                strstate(cur->tcp.state),
                cur->tcp.local_seq - cur->tcp.local_start,
                cur->tcp.remote_seq - cur->tcp.remote_start,
                cur->tcp.acked - cur->tcp.local_start);

        // Session found
        if (cur->tcp.state == TCP_CLOSING || cur->tcp.state == TCP_CLOSE) {
            log_android(ANDROID_LOG_WARN, "%s was closed", session);
            write_rst(args, &cur->tcp);
            return 0;
        } else {
            int oldstate = cur->tcp.state;
            uint32_t oldlocal = cur->tcp.local_seq;
            uint32_t oldremote = cur->tcp.remote_seq;

            log_android(ANDROID_LOG_DEBUG, "%s handling", session);

            if (!tcphdr->syn)
                cur->tcp.time = time(NULL);
            cur->tcp.send_window = ((uint32_t) ntohs(tcphdr->window)) << cur->tcp.send_scale;
            cur->tcp.unconfirmed = 0;

            // FIN consumes the sequence number immediately after this packet's
            // payload.  Retain that metadata even when an earlier data gap
            // means the FIN cannot be consumed yet.
            if (tcphdr->fin) {
                uint32_t fin_seq = ntohl(tcphdr->seq) + datalen;
                if (cur->tcp.client_fin_seen &&
                    compare_u32(cur->tcp.client_fin_seq, fin_seq) != 0) {
                    log_android(ANDROID_LOG_ERROR, "%s conflicting FIN sequence", session);
                    write_rst(args, &cur->tcp);
                    return 0;
                }
                if (!cur->tcp.client_fin_seen) {
                    cur->tcp.client_fin_seq = fin_seq;
                    if (compare_u32(fin_seq, cur->tcp.remote_seq) < 0 ||
                        trim_tcp_queue_to_fin(&cur->tcp) < 0) {
                        log_android(ANDROID_LOG_ERROR,
                                    "%s FIN follows already-forwarded data", session);
                        write_rst(args, &cur->tcp);
                        return 0;
                    }
                    cur->tcp.client_fin_seen = 1;
                }
            }

            // Queue data to forward
            if (datalen) {
                if (cur->socket < 0) {
                    uint32_t seq = ntohl(tcphdr->seq);
                    uint32_t end = seq + (uint32_t) datalen;
                    // A released upstream cannot accept new bytes, but a
                    // retransmission of bytes consumed before the FIN still
                    // needs the ordinary FIN/ACK handling below.  Sequence
                    // comparisons are wrap-safe; datalen is uint16_t, so the
                    // segment cannot span more than one sequence space.
                    if (!cur->tcp.client_fin_consumed ||
                        compare_u32(seq, cur->tcp.client_fin_seq) >= 0 ||
                        compare_u32(end, cur->tcp.client_fin_seq) > 0) {
                        log_android(ANDROID_LOG_ERROR,
                                    "%s data while local closed", session);
                        write_rst(args, &cur->tcp);
                        return 0;
                    }
                    log_android(ANDROID_LOG_WARN,
                                "%s duplicate consumed data after local close", session);
                    datalen = 0;
                }
                if (cur->tcp.client_fin_seen) {
                    uint32_t seq = ntohl(tcphdr->seq);
                    uint32_t end = seq + datalen;
                    if (compare_u32(seq, cur->tcp.client_fin_seq) >= 0) {
                        log_android(ANDROID_LOG_ERROR,
                                    "%s data after client FIN", session);
                        write_rst(args, &cur->tcp);
                        return 0;
                    }
                    if (compare_u32(end, cur->tcp.client_fin_seq) > 0)
                        datalen = (uint16_t) (cur->tcp.client_fin_seq - seq);
                }
                if (datalen > 0)
                    queue_tcp(args, tcphdr, session, &cur->tcp, data, datalen);
            }

            if (tcphdr->rst /* +ACK */) {
                // No sequence check
                // http://tools.ietf.org/html/rfc1122#page-87
                log_android(ANDROID_LOG_WARN, "%s received reset", session);
                cur->tcp.state = TCP_CLOSING;
                return 0;
            } else {
                int control = tcphdr->syn || tcphdr->fin;
                if (tcphdr->ack) {
                    uint32_t ack = ntohl(tcphdr->ack_seq);
                    if (ack == cur->tcp.local_seq) {
                        cur->tcp.acked = ack;

                        if (cur->tcp.state == TCP_SYN_RECV)
                            cur->tcp.state = TCP_ESTABLISHED;
                        else if (cur->tcp.state == TCP_LAST_ACK) {
                            cur->tcp.server_fin_acked = 1;
                            cur->tcp.state = TCP_CLOSING;
                        } else if (cur->tcp.state == TCP_FIN_WAIT1) {
                            if (cur->tcp.server_fin_sent)
                                cur->tcp.server_fin_acked = 1;
                            cur->tcp.state = cur->tcp.client_fin_consumed
                                                     ? TCP_CLOSING : TCP_FIN_WAIT2;
                        } else if (cur->tcp.state == TCP_ESTABLISHED ||
                                   cur->tcp.state == TCP_CLOSE_WAIT ||
                                   cur->tcp.state == TCP_FIN_WAIT2) {
                            // A regular ACK, or the ACK of already-consumed
                            // client data/FIN.
                        } else {
                            log_android(ANDROID_LOG_ERROR, "%s invalid state", session);
                            return 0;
                        }
                    } else if (compare_u32(ack, cur->tcp.local_seq) < 0) {
                        if ((uint32_t) (ack + 1) == cur->tcp.local_seq) {
                            // Keep alive
                            if (cur->tcp.state == TCP_ESTABLISHED) {
                                int on = 1;
                                if (setsockopt(cur->socket, SOL_SOCKET, SO_KEEPALIVE,
                                               &on, sizeof(on)))
                                    log_android(ANDROID_LOG_ERROR,
                                                "%s setsockopt SO_KEEPALIVE error %d: %s",
                                                session, errno, strerror(errno));
                                else
                                    log_android(ANDROID_LOG_WARN,
                                                "%s enabled keep alive", session);
                            } else
                                log_android(ANDROID_LOG_WARN, "%s keep alive", session);
                        } else if (compare_u32(ack, cur->tcp.acked) <= 0)
                            log_android(
                                    ack == cur->tcp.acked ? ANDROID_LOG_WARN : ANDROID_LOG_ERROR,
                                    "%s repeated ACK %u/%u",
                                    session,
                                    ack - cur->tcp.local_start,
                                    cur->tcp.acked - cur->tcp.local_start);
                        else {
                            log_android(ANDROID_LOG_WARN, "%s previous ACK %u",
                                        session, ack - cur->tcp.local_seq);
                            cur->tcp.acked = ack;
                        }
                        // A FIN retransmission may accompany a previous ACK;
                        // continue below so it is handled idempotently.
                    } else {
                        log_android(ANDROID_LOG_ERROR, "%s future ACK", session);
                        write_rst(args, &cur->tcp);
                        return 0;
                    }
                } else if (!control) {
                    log_android(ANDROID_LOG_ERROR, "%s unknown packet", session);
                    return 0;
                }

                if (tcphdr->fin) {
                    if (cur->tcp.client_fin_consumed) {
                        log_android(ANDROID_LOG_WARN, "%s repeated FIN", session);
                        if (write_ack(args, &cur->tcp) >= 0)
                            cur->tcp.client_fin_acked = 1;
                    } else if (consume_client_fin(args, cur, session) > 0) {
                        if (write_ack(args, &cur->tcp) >= 0)
                            cur->tcp.client_fin_acked = 1;
                    }
                }
            }

            if (cur->tcp.state != oldstate ||
                cur->tcp.local_seq != oldlocal ||
                cur->tcp.remote_seq != oldremote)
                log_android(ANDROID_LOG_INFO, "%s > %s loc %u rem %u",
                            session,
                            strstate(cur->tcp.state),
                            cur->tcp.local_seq - cur->tcp.local_start,
                            cur->tcp.remote_seq - cur->tcp.remote_start);
        }
    }

    return 1;
}

static uint32_t tcp_segment_end(const struct segment *s) {
    return s->seq + (uint32_t) s->len;
}

/* A FIN declares that no byte at or after client_fin_seq is valid.  Drop
 * speculative out-of-order data at that boundary, but report data already
 * sent beyond it as a protocol conflict instead of silently rewinding the
 * upstream stream. */
static int trim_tcp_queue_to_fin(struct tcp_session *cur) {
    struct segment **link = &cur->forward;
    while (*link != NULL) {
        struct segment *s = *link;
        if (compare_u32(s->seq, cur->client_fin_seq) >= 0) {
            if (s->sent != 0)
                return -1;
            *link = s->next;
            free_tcp_segment(s);
            continue;
        }

        uint32_t end = tcp_segment_end(s);
        if (compare_u32(end, cur->client_fin_seq) > 0) {
            uint32_t new_len = cur->client_fin_seq - s->seq;
            if (s->sent > new_len)
                return -1;
            s->len = (uint16_t) new_len;
        }
        link = &s->next;
    }
    return 0;
}

static void free_tcp_segment(struct segment *s) {
    ng_free(s->data, __FILE__, __LINE__);
    ng_free(s, __FILE__, __LINE__);
}

/* Remove a prefix while retaining the ownership and sent offset of a node. */
static void trim_tcp_segment_prefix(struct segment *s, uint32_t prefix) {
    if (prefix == 0)
        return;

    memmove(s->data, s->data + prefix, s->len - prefix);
    s->seq += prefix;
    s->len = (uint16_t) (s->len - prefix);
    if (s->sent > prefix)
        s->sent = (uint16_t) (s->sent - prefix);
    else
        s->sent = 0;
}

static void trim_tcp_queue_to_remote(struct tcp_session *cur) {
    while (cur->forward != NULL && compare_u32(cur->forward->seq, cur->remote_seq) < 0) {
        struct segment *s = cur->forward;
        uint32_t prefix = cur->remote_seq - s->seq;
        if (prefix >= s->len) {
            cur->forward = s->next;
            free_tcp_segment(s);
        } else {
            trim_tcp_segment_prefix(s, prefix);
            break;
        }
    }
}

static int can_merge_tcp_segments(const struct segment *a, const struct segment *b) {
    /* A PSH on a must remain a boundary: it flushes the bytes ending at a. */
    return !a->psh && b->sent == 0 &&
           a->len <= UINT16_MAX - b->len;
}

static void merge_tcp_segments(struct segment *a, struct segment *b) {
    uint16_t old_len = a->len;
    uint16_t total = (uint16_t) (a->len + b->len);
    uint8_t *data = ng_malloc(total, "merged tcp segment");
    memcpy(data, a->data, old_len);
    memcpy(data + old_len, b->data, b->len);
    ng_free(a->data, __FILE__, __LINE__);
    a->data = data;
    a->len = total;
    a->psh = b->psh;
    a->next = b->next;
    free_tcp_segment(b);
}

/* Keep the queue sorted, non-overlapping and anchored at remote_seq. */
static void normalize_tcp_queue(struct tcp_session *cur) {
    trim_tcp_queue_to_remote(cur);

    struct segment *a = cur->forward;
    while (a != NULL) {
        if (a->len == 0 || a->sent > a->len) {
            struct segment *next = a->next;
            if (a->len == 0) {
                if (cur->forward == a)
                    cur->forward = next;
                else {
                    struct segment *p = cur->forward;
                    while (p->next != a)
                        p = p->next;
                    p->next = next;
                }
                free_tcp_segment(a);
                a = next;
                continue;
            }
            a->sent = a->len;
        }

        struct segment *b = a->next;
        if (b == NULL)
            break;

        uint32_t end = tcp_segment_end(a);
        int order = compare_u32(b->seq, end);
        if (order < 0) {
            uint32_t prefix = end - b->seq;
            if (prefix >= b->len) {
                a->next = b->next;
                free_tcp_segment(b);
                continue;
            }
            trim_tcp_segment_prefix(b, prefix);
            continue;
        }

        if (order == 0 && can_merge_tcp_segments(a, b)) {
            merge_tcp_segments(a, b);
            continue;
        }
        a = b;
    }
}

static void insert_tcp_segment(struct tcp_session *cur, uint32_t seq,
                               const uint8_t *data, uint16_t datalen, int psh) {
    if (datalen == 0)
        return;

    struct segment *n = ng_malloc(sizeof(struct segment), "tcp segment");
    n->seq = seq;
    n->len = datalen;
    n->sent = 0;
    n->psh = psh;
    n->data = ng_malloc(datalen, "tcp segment data");
    memcpy(n->data, data, datalen);

    struct segment *p = NULL;
    struct segment *s = cur->forward;
    while (s != NULL && compare_u32(s->seq, seq) < 0) {
        p = s;
        s = s->next;
    }
    n->next = s;
    if (p == NULL)
        cur->forward = n;
    else
        p->next = n;
}

void queue_tcp(const struct arguments *args,
               const struct tcphdr *tcphdr,
               const char *session, struct tcp_session *cur,
               const uint8_t *data, uint16_t datalen) {
    (void) args;
    if (datalen == 0)
        return;

    normalize_tcp_queue(cur);

    uint32_t seq = ntohl(tcphdr->seq);
    if (compare_u32(seq, cur->remote_seq) < 0) {
        uint32_t prefix = cur->remote_seq - seq;
        if (prefix >= datalen) {
            log_android(ANDROID_LOG_WARN, "%s already forwarded %u..%u",
                        session,
                        seq - cur->remote_start, seq + datalen - cur->remote_start);
            return;
        }
        data += prefix;
        datalen = (uint16_t) (datalen - prefix);
        seq = cur->remote_seq;
    }

    uint32_t cursor = 0;
    uint32_t end = seq + (uint32_t) datalen;
    struct segment *s = cur->forward;
    while (s != NULL && cursor < datalen) {
        uint32_t s_end = tcp_segment_end(s);
        if (compare_u32(s_end, seq) <= 0) {
            s = s->next;
            continue;
        }
        if (compare_u32(s->seq, end) >= 0)
            break;

        uint32_t covered_start = compare_u32(s->seq, seq) > 0 ? s->seq - seq : 0;
        uint32_t covered_end = compare_u32(s_end, end) < 0 ? s_end - seq : datalen;
        if (covered_start > cursor) {
            uint16_t gap = (uint16_t) (covered_start - cursor);
            insert_tcp_segment(cur, seq + cursor, data + cursor, gap,
                               tcphdr->psh && covered_start == datalen);
        }
        if (covered_end > cursor)
            cursor = covered_end;
        s = s->next;
    }

    if (cursor < datalen) {
        uint16_t gap = (uint16_t) (datalen - cursor);
        insert_tcp_segment(cur, seq + cursor, data + cursor, gap, tcphdr->psh);
    }

    normalize_tcp_queue(cur);
}

int open_tcp_socket(const struct arguments *args,
                    struct tcp_session *cur, const struct allowed *redirect) {
    int sock;
    int version;
    // The later connect event must negotiate SOCKS5 only on a proxy socket.
    cur->use_socks5 = redirect == NULL && *socks5_addr && socks5_port;
    if (redirect == NULL) {
        if (cur->use_socks5)
            version = (strstr(socks5_addr, ":") == NULL ? 4 : 6);
        else
            version = cur->version;
    } else
        version = (strstr(redirect->raddr, ":") == NULL ? 4 : 6);

    // Get TCP socket
    if ((sock = socket(version == 4 ? PF_INET : PF_INET6, SOCK_STREAM, 0)) < 0) {
        log_android(ANDROID_LOG_ERROR, "socket error %d: %s", errno, strerror(errno));
        return -1;
    }

    // Protect
    if (protect_socket(args, sock) < 0) {
        close(sock);
        return -1;
    }

    int on = 1;
    if (setsockopt(sock, SOL_TCP, TCP_NODELAY, &on, sizeof(on)) < 0)
        log_android(ANDROID_LOG_ERROR, "setsockopt TCP_NODELAY error %d: %s",
                    errno, strerror(errno));

    // Set non blocking
    int flags = fcntl(sock, F_GETFL, 0);
    if (flags < 0 || fcntl(sock, F_SETFL, flags | O_NONBLOCK) < 0) {
        log_android(ANDROID_LOG_ERROR, "fcntl socket O_NONBLOCK error %d: %s",
                    errno, strerror(errno));
        close(sock);
        return -1;
    }

    // Build target address
    struct sockaddr_in addr4 = {0};
    struct sockaddr_in6 addr6 = {0};
    if (redirect == NULL) {
        if (cur->use_socks5) {
            log_android(ANDROID_LOG_WARN, "TCP%d SOCKS5 to %s/%u",
                        version, socks5_addr, socks5_port);

            if (version == 4) {
                addr4.sin_family = AF_INET;
                inet_pton(AF_INET, socks5_addr, &addr4.sin_addr);
                addr4.sin_port = htons(socks5_port);
            } else {
                addr6.sin6_family = AF_INET6;
                inet_pton(AF_INET6, socks5_addr, &addr6.sin6_addr);
                addr6.sin6_port = htons(socks5_port);
            }
        } else {
            if (version == 4) {
                addr4.sin_family = AF_INET;
                addr4.sin_addr.s_addr = (__be32) cur->daddr.ip4;
                addr4.sin_port = cur->dest;
            } else {
                addr6.sin6_family = AF_INET6;
                memcpy(&addr6.sin6_addr, &cur->daddr.ip6, 16);
                addr6.sin6_port = cur->dest;
            }
        }
    } else {
        log_android(ANDROID_LOG_WARN, "TCP%d redirect to %s/%u",
                    version, redirect->raddr, redirect->rport);

        if (version == 4) {
            addr4.sin_family = AF_INET;
            inet_pton(AF_INET, redirect->raddr, &addr4.sin_addr);
            addr4.sin_port = htons(redirect->rport);
        } else {
            addr6.sin6_family = AF_INET6;
            inet_pton(AF_INET6, redirect->raddr, &addr6.sin6_addr);
            addr6.sin6_port = htons(redirect->rport);
        }
    }

    // Initiate connect
    int err = connect(sock,
                      (version == 4 ? (const struct sockaddr *) &addr4
                                    : (const struct sockaddr *) &addr6),
                      (socklen_t) (version == 4
                                   ? sizeof(struct sockaddr_in)
                                   : sizeof(struct sockaddr_in6)));
    if (err < 0 && errno != EINPROGRESS) {
        log_android(ANDROID_LOG_ERROR, "connect error %d: %s", errno, strerror(errno));
        close(sock);
        return -1;
    }

    return sock;
}

int write_syn_ack(const struct arguments *args, struct tcp_session *cur) {
    if (write_tcp(args, cur, NULL, 0, 1, 1, 0, 0) < 0) {
        cur->state = TCP_CLOSING;
        return -1;
    }
    return 0;
}

int write_ack(const struct arguments *args, struct tcp_session *cur) {
    if (write_tcp(args, cur, NULL, 0, 0, 1, 0, 0) < 0) {
        cur->state = TCP_CLOSING;
        return -1;
    }
    return 0;
}

int write_data(const struct arguments *args, struct tcp_session *cur,
               const uint8_t *buffer, size_t length) {
    if (write_tcp(args, cur, buffer, length, 0, 1, 0, 0) < 0) {
        cur->state = TCP_CLOSING;
        return -1;
    }
    return 0;
}

int write_fin_ack(const struct arguments *args, struct tcp_session *cur) {
    if (write_tcp(args, cur, NULL, 0, 0, 1, 1, 0) < 0) {
        cur->state = TCP_CLOSING;
        return -1;
    }
    return 0;
}

void write_rst(const struct arguments *args, struct tcp_session *cur) {
    // https://www.snellman.net/blog/archive/2016-02-01-tcp-rst/
    int ack = 0;
    if (cur->state == TCP_LISTEN) {
        ack = 1;
        cur->remote_seq++; // SYN
    }
    write_tcp(args, cur, NULL, 0, 0, ack, 0, 1);
    if (cur->state != TCP_CLOSE)
        cur->state = TCP_CLOSING;
}

ssize_t write_tcp(const struct arguments *args, const struct tcp_session *cur,
                  const uint8_t *data, size_t datalen,
                  int syn, int ack, int fin, int rst) {
    size_t len;
    u_int8_t *buffer;
    struct tcphdr *tcp;
    uint16_t csum;
    char source[INET6_ADDRSTRLEN + 1];
    char dest[INET6_ADDRSTRLEN + 1];

    // Build packet
    int optlen = (syn ? 4 + 3 + 1 : 0);
    uint8_t *options;
    if (cur->version == 4) {
        len = sizeof(struct iphdr) + sizeof(struct tcphdr) + optlen + datalen;
        buffer = ng_malloc(len, "tcp write4");
        struct iphdr *ip4 = (struct iphdr *) buffer;
        tcp = (struct tcphdr *) (buffer + sizeof(struct iphdr));
        options = buffer + sizeof(struct iphdr) + sizeof(struct tcphdr);
        if (datalen)
            memcpy(buffer + sizeof(struct iphdr) + sizeof(struct tcphdr) + optlen, data, datalen);

        // Build IP4 header
        memset(ip4, 0, sizeof(struct iphdr));
        ip4->version = 4;
        ip4->ihl = sizeof(struct iphdr) >> 2;
        ip4->tot_len = htons(len);
        ip4->ttl = IPDEFTTL;
        ip4->protocol = IPPROTO_TCP;
        ip4->saddr = cur->daddr.ip4;
        ip4->daddr = cur->saddr.ip4;

        // Calculate IP4 checksum
        ip4->check = ~calc_checksum(0, (uint8_t *) ip4, sizeof(struct iphdr));

        // Calculate TCP4 checksum
        struct ippseudo pseudo;
        memset(&pseudo, 0, sizeof(struct ippseudo));
        pseudo.ippseudo_src.s_addr = (__be32) ip4->saddr;
        pseudo.ippseudo_dst.s_addr = (__be32) ip4->daddr;
        pseudo.ippseudo_p = ip4->protocol;
        pseudo.ippseudo_len = htons(sizeof(struct tcphdr) + optlen + datalen);

        csum = calc_checksum(0, (uint8_t *) &pseudo, sizeof(struct ippseudo));
    } else {
        len = sizeof(struct ip6_hdr) + sizeof(struct tcphdr) + optlen + datalen;
        buffer = ng_malloc(len, "tcp write 6");
        struct ip6_hdr *ip6 = (struct ip6_hdr *) buffer;
        tcp = (struct tcphdr *) (buffer + sizeof(struct ip6_hdr));
        options = buffer + sizeof(struct ip6_hdr) + sizeof(struct tcphdr);
        if (datalen)
            memcpy(buffer + sizeof(struct ip6_hdr) + sizeof(struct tcphdr) + optlen, data, datalen);

        // Build IP6 header
        memset(ip6, 0, sizeof(struct ip6_hdr));
        ip6->ip6_ctlun.ip6_un1.ip6_un1_plen = htons(len - sizeof(struct ip6_hdr));
        ip6->ip6_ctlun.ip6_un1.ip6_un1_nxt = IPPROTO_TCP;
        ip6->ip6_ctlun.ip6_un1.ip6_un1_hlim = IPDEFTTL;
        ip6->ip6_ctlun.ip6_un2_vfc = 0x60;
        memcpy(&(ip6->ip6_src), &cur->daddr.ip6, 16);
        memcpy(&(ip6->ip6_dst), &cur->saddr.ip6, 16);

        // Calculate TCP6 checksum
        struct ip6_hdr_pseudo pseudo;
        memset(&pseudo, 0, sizeof(struct ip6_hdr_pseudo));
        memcpy(&pseudo.ip6ph_src, &ip6->ip6_dst, 16);
        memcpy(&pseudo.ip6ph_dst, &ip6->ip6_src, 16);
        pseudo.ip6ph_len = ip6->ip6_ctlun.ip6_un1.ip6_un1_plen;
        pseudo.ip6ph_nxt = ip6->ip6_ctlun.ip6_un1.ip6_un1_nxt;

        csum = calc_checksum(0, (uint8_t *) &pseudo, sizeof(struct ip6_hdr_pseudo));
    }


    // Build TCP header
    memset(tcp, 0, sizeof(struct tcphdr));
    tcp->source = cur->dest;
    tcp->dest = cur->source;
    tcp->seq = htonl(cur->local_seq);
    tcp->ack_seq = htonl((uint32_t) (cur->remote_seq));
    tcp->doff = (__u16) ((sizeof(struct tcphdr) + optlen) >> 2);
    tcp->syn = (__u16) syn;
    tcp->ack = (__u16) ack;
    tcp->fin = (__u16) fin;
    tcp->rst = (__u16) rst;
    tcp->window = htons(cur->recv_window >> cur->recv_scale);

    if (!tcp->ack)
        tcp->ack_seq = 0;

    // TCP options
    if (syn) {
        // In tethering compatibility mode, advertise a clamped MSS to the peer
        // so it sizes its segments to fit constrained upstream paths without
        // relying on PMTUD ICMP (#478).
        // The MSS option value goes on the wire in network byte order (the
        // parser reads it with ntohs, see handle SYN above); htons is required
        // here for the clamp to take effect - the value must not be written in
        // host order.
        uint16_t mss = get_default_mss(cur->version);
        if (args->ctx->tcp_mss_clamp && mss > TCP_MSS_CLAMP)
            mss = TCP_MSS_CLAMP;

        *(options) = 2; // MSS
        *(options + 1) = 4; // total option length
        *((uint16_t *) (options + 2)) = htons(mss);

        *(options + 4) = 3; // window scale
        *(options + 5) = 3; // total option length
        *(options + 6) = cur->recv_scale;

        *(options + 7) = 0; // End, padding
    }

    // Continue checksum
    csum = calc_checksum(csum, (uint8_t *) tcp, sizeof(struct tcphdr));
    csum = calc_checksum(csum, options, (size_t) optlen);
    csum = calc_checksum(csum, data, datalen);
    tcp->check = ~csum;

    inet_ntop(cur->version == 4 ? AF_INET : AF_INET6,
              cur->version == 4 ? (const void *) &cur->saddr.ip4 : (const void *) &cur->saddr.ip6,
              source, sizeof(source));
    inet_ntop(cur->version == 4 ? AF_INET : AF_INET6,
              cur->version == 4 ? (const void *) &cur->daddr.ip4 : (const void *) &cur->daddr.ip6,
              dest, sizeof(dest));

    // Send packet
    log_android(ANDROID_LOG_DEBUG,
                "TCP sending%s%s%s%s to tun %s/%u seq %u ack %u data %u",
                (tcp->syn ? " SYN" : ""),
                (tcp->ack ? " ACK" : ""),
                (tcp->fin ? " FIN" : ""),
                (tcp->rst ? " RST" : ""),
                dest, ntohs(tcp->dest),
                ntohl(tcp->seq) - cur->local_start,
                ntohl(tcp->ack_seq) - cur->remote_start,
                datalen);

    ssize_t res = write(args->tun, buffer, len);

    // Write pcap record
    if (res >= 0) {
        if (pcap_file != NULL)
            write_pcap_rec(buffer, (size_t) res);
    } else
        log_android(ANDROID_LOG_ERROR, "TCP write%s%s%s%s data %d error %d: %s",
                    (tcp->syn ? " SYN" : ""),
                    (tcp->ack ? " ACK" : ""),
                    (tcp->fin ? " FIN" : ""),
                    (tcp->rst ? " RST" : ""),
                    datalen,
                    errno, strerror((errno)));

    ng_free(buffer, __FILE__, __LINE__);

    if (res != len) {
        log_android(ANDROID_LOG_ERROR, "TCP write %d/%d", res, len);
        return -1;
    }

    return res;
}
