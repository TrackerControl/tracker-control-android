/* Production-bound routing and policy regressions through handle_ip(). */

#include <arpa/inet.h>
#include <netinet/ip.h>
#include <netinet/tcp.h>
#include <netinet/udp.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "netguard.h"
#include "udp_state.h"

static int failures;
static int unexpected_handler_calls;
static int policy_calls;
static int uid_calls;
static int wireguard_writes;
static int rst_writes;
static int blocked_udp_calls;
static int expect_direct;
static int direct_calls;
static struct allowed *last_tcp_redirect;
static int configured_uid = 10042;
static int policy_allowed = 1;
static int blocked_udp;
static jint last_policy_uid = -1;
static struct allowed allowed_empty;
static struct allowed doh_redirect = {.raddr = "127.0.0.1", .rport = 5353};
static int use_dns_proxy;
static int dns_sends;
static struct sockaddr_in dns_destination;

FILE *pcap_file;
int loglevel = ANDROID_LOG_WARN;
_Atomic int wg_required = 1;

#define CHECK(condition, message)                                           \
    do {                                                                    \
        if (!(condition)) {                                                 \
            fprintf(stderr, "FAIL: %s\n", (message));                     \
            failures++;                                                     \
        }                                                                   \
    } while (0)

static struct context context;
static struct arguments args;

// Replace only the shared-library boundary; exercise the real C policy cache.
static int bridge_route_calls;
static jint bridge_override = -1;
static int bridge_default = 1;

static int bridge_abi(void) { return 2; }
static void bridge_set(const jint *uids, int count, int default_tunnel) {
    CHECK(count <= 1, "fixture supports one routing override");
    bridge_override = count > 0 ? uids[0] : -1;
    bridge_default = default_tunnel;
}
static void bridge_clear(void) {
    bridge_override = -1;
    bridge_default = 1;
}
static int bridge_is_tunnel(jint uid) {
    bridge_route_calls++;
    return uid == bridge_override ? !bridge_default : bridge_default;
}
static int bridge_wants(int local, int dns, int tunnel, int direct_dns) {
    return local && !dns ? 0 : dns && !direct_dns ? 1 : tunnel;
}
// A split tunnel whose AllowedIPs are only 192.168.178.0/24. The prefix
// matching itself is Rust's, and tested there.
static int bridge_split;
static int bridge_dest_tunnelled(int version, const void *daddr) {
    const uint8_t *b = daddr;
    return !bridge_split || (version == 4 && b[0] == 192 && b[1] == 168 && b[2] == 178);
}
void *__wrap_dlopen(const char *name, int flags) {
    (void) flags;
    CHECK(strcmp(name, "libwgbridge.so") == 0, "only the policy bridge is loaded");
    return (void *) (uintptr_t) 1;
}
void *__wrap_dlsym(void *handle, const char *name) {
    (void) handle;
    if (strcmp(name, "tc_policy_abi_version") == 0) return (void *) bridge_abi;
    if (strcmp(name, "tc_policy_set_route_uids") == 0) return (void *) bridge_set;
    if (strcmp(name, "tc_policy_clear_route_uids") == 0) return (void *) bridge_clear;
    if (strcmp(name, "tc_policy_is_tunnel_uid") == 0) return (void *) bridge_is_tunnel;
    if (strcmp(name, "tc_policy_wants_tunnel") == 0) return (void *) bridge_wants;
    if (strcmp(name, "tc_policy_dest_tunnelled") == 0) return (void *) bridge_dest_tunnelled;
    CHECK(0, "policy bridge requests a recognised symbol");
    return NULL;
}

void log_android(int priority, const char *format, ...) {
    (void) priority;
    (void) format;
}

void *ng_malloc(size_t size, const char *tag) {
    (void) tag;
    return calloc(1, size);
}

void ng_free(void *pointer, const char *file, int line) {
    (void) file;
    (void) line;
    free(pointer);
}

uint16_t calc_checksum(uint16_t start, const uint8_t *buffer, size_t length) {
    (void) start;
    (void) buffer;
    (void) length;
    return 1;
}

void hex2bytes(const char *hex, uint8_t *buffer) {
    (void) hex;
    (void) buffer;
    unexpected_handler_calls++;
}

jint get_uid_q(const struct arguments *unused, jint version, jint protocol,
              const char *source, jint sport, const char *dest, jint dport) {
    (void) unused;
    (void) version;
    (void) protocol;
    (void) source;
    (void) sport;
    (void) dest;
    (void) dport;
    uid_calls++;
    return configured_uid;
}

jobject create_packet(const struct arguments *unused, jint version, jint protocol,
                      const char *flags, const char *source, jint sport,
                      const char *dest, jint dport, const char *data, jint uid,
                      jboolean allowed) {
    (void) unused;
    (void) version;
    (void) protocol;
    (void) flags;
    (void) source;
    (void) sport;
    (void) dest;
    (void) dport;
    (void) data;
    (void) allowed;
    last_policy_uid = uid;
    return (jobject) (uintptr_t) 1;
}

struct allowed *is_address_allowed(const struct arguments *unused,
                                   jobject objPacket) {
    (void) unused;
    (void) objPacket;
    policy_calls++;
    return policy_allowed ? (use_dns_proxy ? &doh_redirect : &allowed_empty) : NULL;
}

int write_wireguard_packet(const void *packet, size_t length,
                           ssize_t *written, int *write_errno) {
    (void) packet;
    if (!atomic_load(&wg_required))
        return 0;
    wireguard_writes++;
    if (written != NULL)
        *written = (ssize_t) length;
    if (write_errno != NULL)
        *write_errno = 0;
    return 1;
}

ssize_t write_tcp(const struct arguments *unused, const struct tcp_session *cur,
                  const uint8_t *data, size_t datalen, int syn, int ack,
                  int fin, int rst) {
    (void) unused;
    (void) cur;
    (void) data;
    (void) datalen;
    (void) syn;
    (void) ack;
    (void) fin;
    if (!rst)
        unexpected_handler_calls++;
    else
        rst_writes++;
    return 0;
}

void write_rst(const struct arguments *unused, struct tcp_session *cur) {
    (void) unused;
    (void) cur;
    unexpected_handler_calls++;
}

int __real_get_udp_session_state(const struct arguments *args, const uint8_t *packet,
                                 const uint8_t *payload);

int __wrap_get_udp_session_state(const struct arguments *args, const uint8_t *packet,
                                 const uint8_t *payload) {
    if (use_dns_proxy)
        return __real_get_udp_session_state(args, packet, payload);
    return blocked_udp ? UDP_BLOCKED : -1;
}

void __wrap_block_udp(const struct arguments *unused, const uint8_t *packet,
               size_t length, const uint8_t *payload, int uid) {
    (void) unused;
    (void) packet;
    (void) length;
    (void) payload;
    (void) uid;
    blocked_udp_calls++;
    blocked_udp = 1;
}

jboolean handle_icmp(const struct arguments *unused, const uint8_t *packet,
                     size_t length, const uint8_t *payload, int uid,
                     const int epoll_fd) {
    (void) unused;
    (void) packet;
    (void) length;
    (void) payload;
    (void) uid;
    (void) epoll_fd;
    unexpected_handler_calls++;
    return 0;
}

jboolean __real_handle_udp(const struct arguments *args, const uint8_t *packet,
                           size_t length, const uint8_t *payload, int uid,
                           struct allowed *redirect, int epoll_fd);

jboolean __wrap_handle_udp(const struct arguments *args, const uint8_t *packet,
                           size_t length, const uint8_t *payload, int uid,
                           struct allowed *redirect, int epoll_fd) {
    if (use_dns_proxy)
        return __real_handle_udp(args, packet, length, payload, uid, redirect, epoll_fd);
    if (expect_direct)
        direct_calls++;
    else
        unexpected_handler_calls++;
    return 0;
}

int protect_socket(const struct arguments *unused, int socket) {
    (void) unused;
    (void) socket;
    return 0;
}

int __wrap_socket(int domain, int type, int protocol) {
    // Keep fcntl, epoll registration and close real without opening a network socket.
    CHECK(domain == AF_INET && type == SOCK_DGRAM && protocol == IPPROTO_UDP,
          "the DNS proxy uses an IPv4 UDP socket");
    int descriptors[2];
    if (pipe(descriptors) < 0)
        return -1;
    close(descriptors[1]);
    return descriptors[0];
}

void account_usage(const struct arguments *unused, jint version, jint protocol,
                   const char *destination, jint port, jint uid,
                   jlong sent, jlong received) {
}

ssize_t __wrap_sendto(int socket, const void *buffer, size_t length, int flags,
                      const struct sockaddr *destination, socklen_t address_length) {
    dns_sends++;
    CHECK(address_length == sizeof(dns_destination) && destination->sa_family == AF_INET,
          "DNS socket sends to an IPv4 destination");
    if (address_length == sizeof(dns_destination))
        memcpy(&dns_destination, destination, sizeof(dns_destination));
    return (ssize_t) length;
}

jboolean handle_tcp(const struct arguments *unused, const uint8_t *packet,
                    size_t length, const uint8_t *payload, int uid, int allowed,
                    struct allowed *redirect, const int epoll_fd) {
    (void) unused;
    (void) packet;
    (void) length;
    (void) payload;
    (void) uid;
    (void) allowed;
    last_tcp_redirect = redirect;
    (void) epoll_fd;
    if (expect_direct)
        direct_calls++;
    else
        unexpected_handler_calls++;
    return 0;
}

static void reset_fakes(void) {
    policy_calls = 0;
    uid_calls = 0;
    wireguard_writes = 0;
    rst_writes = 0;
    blocked_udp_calls = 0;
    expect_direct = 0;
    direct_calls = 0;
    bridge_split = 0;
    unexpected_handler_calls = 0;
    last_policy_uid = -1;
    blocked_udp = 0;
    configured_uid = 10042;
    policy_allowed = 1;
    route_flow_invalidate();
    tcp_owner_reset();
}

static size_t make_tcp(uint8_t *packet, uint16_t source_port, int syn, int ack,
                       int psh, const uint8_t *data, size_t data_length) {
    const size_t length = sizeof(struct iphdr) + sizeof(struct tcphdr) + data_length;
    memset(packet, 0, length);
    struct iphdr *ip4 = (struct iphdr *) packet;
    ip4->version = 4;
    ip4->ihl = 5;
    ip4->tot_len = htons((uint16_t) length);
    ip4->protocol = IPPROTO_TCP;
    inet_pton(AF_INET, "192.0.2.10", &ip4->saddr);
    inet_pton(AF_INET, "198.51.100.10", &ip4->daddr);

    struct tcphdr *tcp = (struct tcphdr *) (packet + sizeof(struct iphdr));
    tcp->source = htons(source_port);
    tcp->dest = htons(443);
    tcp->doff = 5;
    tcp->syn = syn;
    tcp->ack = ack;
    tcp->psh = psh;
    tcp->seq = htonl(1000);
    tcp->ack_seq = htonl(2000);
    if (data_length != 0)
        memcpy(packet + sizeof(struct iphdr) + sizeof(struct tcphdr), data, data_length);
    return length;
}

static size_t make_tcp6(uint8_t *packet, uint16_t source_port, int syn, int ack,
                        int psh, const uint8_t *data, size_t data_length) {
    const size_t length = sizeof(struct ip6_hdr) + sizeof(struct tcphdr) + data_length;
    memset(packet, 0, length);
    struct ip6_hdr *ip6 = (struct ip6_hdr *) packet;
    ip6->ip6_vfc = 0x60;
    ip6->ip6_plen = htons((uint16_t) (sizeof(struct tcphdr) + data_length));
    ip6->ip6_nxt = IPPROTO_TCP;
    inet_pton(AF_INET6, "2001:db8::10", &ip6->ip6_src);
    inet_pton(AF_INET6, "2001:db8::20", &ip6->ip6_dst);

    struct tcphdr *tcp = (struct tcphdr *) (packet + sizeof(struct ip6_hdr));
    tcp->source = htons(source_port);
    tcp->dest = htons(443);
    tcp->doff = 5;
    tcp->syn = syn;
    tcp->ack = ack;
    tcp->psh = psh;
    tcp->seq = htonl(1000);
    tcp->ack_seq = htonl(2000);
    if (data_length != 0)
        memcpy(packet + sizeof(struct ip6_hdr) + sizeof(struct tcphdr), data, data_length);
    return length;
}

static size_t make_udp(uint8_t *packet, uint16_t source_port,
                       const uint8_t *data, size_t data_length) {
    const size_t length = sizeof(struct iphdr) + sizeof(struct udphdr) + data_length;
    memset(packet, 0, length);
    struct iphdr *ip4 = (struct iphdr *) packet;
    ip4->version = 4;
    ip4->ihl = 5;
    ip4->tot_len = htons((uint16_t) length);
    ip4->protocol = IPPROTO_UDP;
    inet_pton(AF_INET, "192.0.2.10", &ip4->saddr);
    inet_pton(AF_INET, "198.51.100.10", &ip4->daddr);

    struct udphdr *udp = (struct udphdr *) (packet + sizeof(struct iphdr));
    udp->source = htons(source_port);
    udp->dest = htons(443);
    udp->len = htons((uint16_t) (sizeof(struct udphdr) + data_length));
    if (data_length != 0)
        memcpy(packet + sizeof(struct iphdr) + sizeof(struct udphdr), data, data_length);
    return length;
}

static void run(const uint8_t *packet, size_t length) {
    int unexpected_before = unexpected_handler_calls;
    handle_ip(&args, packet, length, -1, 0, 1000);
    CHECK(unexpected_handler_calls == unexpected_before,
          "packet does not reach an unexpected native handler");
}

static void test_tcp_revalidation_and_fresh_syn(void) {
    _Alignas(struct iphdr) uint8_t syn_packet[256];
    _Alignas(struct iphdr) uint8_t packet[256];
    const size_t syn_length = make_tcp(syn_packet, 42000, 1, 0, 0, NULL, 0);

    reset_fakes();
    run(syn_packet, syn_length);
    CHECK(policy_calls == 1 && uid_calls == 1 && wireguard_writes == 1,
          "TCP SYN uses the real allow gate and reaches WireGuard once");
    CHECK(last_policy_uid == configured_uid, "TCP policy receives the resolved UID");

    const size_t ack_length = make_tcp(packet, 42000, 0, 1, 0, NULL, 0);
    run(packet, ack_length);
    run(packet, ack_length);
    CHECK(policy_calls == 1 && uid_calls == 1 && wireguard_writes == 3,
          "established allowed TCP packets reuse the real cached verdict");

    route_flow_invalidate();
    policy_allowed = 0;
    configured_uid = 0;
    const size_t data_length = make_tcp(packet, 42000, 0, 1, 1,
                                        (const uint8_t *) "data", 4);
    ((struct tcphdr *) (packet + sizeof(struct iphdr)))->fin = 1;
    run(packet, data_length);
    CHECK(policy_calls == 2 && uid_calls == 1 && wireguard_writes == 3 && rst_writes == 1,
          "invalidated established TCP policy blocks before WireGuard and resets once");
    CHECK(last_policy_uid == 10042,
          "established TCP ACK/PSH/FIN revalidation uses the retained owner when Android reports zero");
    run(packet, data_length);
    CHECK(policy_calls == 2 && wireguard_writes == 3 && rst_writes == 1,
          "repeated blocked TCP packets skip Java, WireGuard, and duplicate resets");

    route_flow_invalidate();
    policy_allowed = 1;
    configured_uid = 10042;
    run(packet, data_length);
    CHECK(policy_calls == 3 && wireguard_writes == 4,
          "a later invalidation rechecks policy and forwards the established flow");

    policy_allowed = 0;
    make_tcp(syn_packet, 42000, 1, 0, 0, NULL, 0);
    run(syn_packet, syn_length);
    CHECK(policy_calls == 4 && wireguard_writes == 4,
          "a reused tuple SYN clears the old verdict and rechecks policy");
    policy_allowed = 1;
}

static void test_tcp_unknown_owner_fails_closed_then_recovers(void) {
    _Alignas(struct iphdr) uint8_t syn_packet[256];
    _Alignas(struct iphdr) uint8_t packet[256];
    const size_t syn_length = make_tcp(syn_packet, 42001, 1, 0, 0, NULL, 0);
    const size_t ack_length = make_tcp(packet, 42001, 0, 1, 1,
                                       (const uint8_t *) "data", 4);

    reset_fakes();
    run(syn_packet, syn_length);
    CHECK(wireguard_writes == 1 && policy_calls == 1,
          "unknown-owner regression starts from an allowed tunnelled SYN");

    route_flow_invalidate();
    tcp_owner_forget(4, &((struct iphdr *) syn_packet)->saddr, 42001,
                     &((struct iphdr *) syn_packet)->daddr, 443);
    configured_uid = 0;
    run(packet, ack_length);
    int verdict = ROUTE_FLOW_VERDICT_UNKNOWN;
    int tunnel = 0;
    int uid_known = 1;
    CHECK(wireguard_writes == 1 && policy_calls == 1,
          "unknown established owner fails closed without Java policy or WireGuard");
    CHECK(route_flow_lookup_verdict(4, IPPROTO_TCP,
                                    &((struct iphdr *) packet)->saddr, 42001,
                                    &((struct iphdr *) packet)->daddr, 443,
                                    &verdict) && verdict == ROUTE_FLOW_VERDICT_UNKNOWN,
          "unknown owner does not pin an allowed TCP verdict");
    CHECK(route_flow_lookup(4, IPPROTO_TCP,
                            &((struct iphdr *) packet)->saddr, 42001,
                            &((struct iphdr *) packet)->daddr, 443,
                            &tunnel, &uid_known) && tunnel == 1 && !uid_known,
          "unknown owner remains unstable in the real route cache");

    configured_uid = 10042;
    run(packet, ack_length);
    CHECK(policy_calls == 2 && wireguard_writes == 2,
          "resolving the owner on the next packet permits a fresh policy decision");
}

static void test_ipv6_tcp_owner_revalidation(void) {
    _Alignas(struct ip6_hdr) uint8_t syn_packet[256];
    _Alignas(struct ip6_hdr) uint8_t packet[256];
    const size_t syn_length = make_tcp6(syn_packet, 42002, 1, 0, 0, NULL, 0);
    const size_t ack_length = make_tcp6(packet, 42002, 0, 1, 1,
                                       (const uint8_t *) "v6", 2);

    reset_fakes();
    run(syn_packet, syn_length);
    CHECK(policy_calls == 1 && uid_calls == 1 && wireguard_writes == 1,
          "IPv6 TCP SYN enters the same owner and WireGuard path");

    route_flow_invalidate();
    configured_uid = 0;
    run(packet, ack_length);
    CHECK(policy_calls == 2 && last_policy_uid == 10042 && wireguard_writes == 2,
          "IPv6 established TCP revalidation uses the retained owner");
}

static void test_root_and_fresh_syn_owner_rules(void) {
    _Alignas(struct iphdr) uint8_t syn_packet[256];
    _Alignas(struct iphdr) uint8_t packet[256];

    reset_fakes();
    configured_uid = 0;
    const size_t root_syn_length = make_tcp(syn_packet, 42003, 1, 0, 0, NULL, 0);
    const size_t root_ack_length = make_tcp(packet, 42003, 0, 1, 1,
                                            (const uint8_t *) "root", 4);
    run(syn_packet, root_syn_length);
    route_flow_invalidate();
    configured_uid = -1;
    run(packet, root_ack_length);
    CHECK(policy_calls == 2 && uid_calls == 1 && last_policy_uid == 0,
          "root-owned SYN remains valid across policy invalidation without a UID lookup");

    reset_fakes();
    configured_uid = 10042;
    const size_t syn_length = make_tcp(syn_packet, 42004, 1, 0, 0, NULL, 0);
    const size_t ack_length = make_tcp(packet, 42004, 0, 1, 1,
                                       (const uint8_t *) "new", 3);
    run(syn_packet, syn_length);
    configured_uid = 10043;
    run(syn_packet, syn_length);
    CHECK(policy_calls == 2 && last_policy_uid == 10043,
          "fresh SYN on a reused tuple replaces the retained owner");
    route_flow_invalidate();
    configured_uid = -1;
    run(packet, ack_length);
    CHECK(policy_calls == 3 && last_policy_uid == 10043,
          "reloaded reused tuple keeps the fresh SYN owner");

    reset_fakes();
    configured_uid = 10042;
    const size_t stale_syn_length = make_tcp(syn_packet, 42005, 1, 0, 0, NULL, 0);
    const size_t stale_ack_length = make_tcp(packet, 42005, 0, 1, 1,
                                             (const uint8_t *) "stale", 5);
    run(syn_packet, stale_syn_length);
    configured_uid = -1;
    run(syn_packet, stale_syn_length);
    CHECK(policy_calls == 2 && last_policy_uid == -1,
          "unresolved fresh SYN does not inherit the previous tuple owner");
    route_flow_invalidate();
    configured_uid = 0;
    int writes_before = wireguard_writes;
    run(packet, stale_ack_length);
    CHECK(policy_calls == 2 && wireguard_writes == writes_before,
          "uncached established zero owner fails closed without policy or WireGuard");
}

static void test_udp_policy_invalidation_and_negative_state(void) {
    _Alignas(struct iphdr) uint8_t packet[256];
    const uint8_t opaque[] = {0x17, 0x03, 0x03, 0x00, 0x01, 0x7f};
    const size_t length = make_udp(packet, 41000, opaque, sizeof(opaque));

    reset_fakes();
    run(packet, length);
    run(packet, length);
    CHECK(policy_calls == 1 && wireguard_writes == 2,
          "allowed UDP/443 tuple caches the real route/policy result");

    route_flow_invalidate();
    policy_allowed = 0;
    run(packet, length);
    CHECK(policy_calls == 2 && wireguard_writes == 2 && blocked_udp_calls == 1,
          "invalidated UDP policy blocks before WireGuard and records negative state");
    run(packet, length);
    CHECK(policy_calls == 2 && wireguard_writes == 2 && blocked_udp_calls == 1,
          "repeated blocked UDP packets use negative state without Java or WireGuard");
}

static void test_closed_udp_dns_reapplies_redirect(void) {
    reset_fakes();
    atomic_store(&wg_required, 0);
    use_dns_proxy = 1;
    dns_sends = 0;
    int epoll_fd = epoll_create(1);
    CHECK(epoll_fd >= 0, "DNS regression fixture opens an epoll descriptor");
    if (epoll_fd < 0)
        goto restore;

    _Alignas(struct iphdr) uint8_t packet[256];
    const uint8_t query[] = {
        0x12, 0x34, 0x01, 0, 0, 1, 0, 0, 0, 0, 0, 0,
        7, 'e', 'x', 'a', 'm', 'p', 'l', 'e', 0, 0, 1, 0, 1
    };
    size_t length = make_udp(packet, 43000, query, sizeof(query));
    struct udphdr *udp = (struct udphdr *) (packet + sizeof(struct iphdr));
    udp->dest = htons(53);

    handle_ip(&args, packet, length, epoll_fd, 0, 1000);
    CHECK(policy_calls == 1 && dns_sends == 1 &&
          dns_destination.sin_addr.s_addr == htonl(INADDR_LOOPBACK) &&
          dns_destination.sin_port == htons(5353),
          "the first query is sent to the DoH proxy");

    struct ng_session *session = context.ng_session;
    CHECK(session != NULL, "the first DNS query creates a native session");
    if (session != NULL) {
        session->udp.time = time(NULL) - UDP_TIMEOUT_53 - 1;
        check_udp_session(&args, session, 1, 1000);
        CHECK(session->udp.state == UDP_CLOSED, "the expired DNS session stays in the table");

        handle_ip(&args, packet, length, epoll_fd, 0, 1000);
        CHECK(policy_calls == 2 && uid_calls == 2,
              "reopening the DNS tuple repeats owner lookup and forwarding policy");
        CHECK(dns_sends == 2 &&
              dns_destination.sin_addr.s_addr == htonl(INADDR_LOOPBACK) &&
              dns_destination.sin_port == htons(5353),
              "the reopened socket sends DNS to the DoH proxy");
    }

    session = context.ng_session;
    if (session != NULL) {
        if (session->socket >= 0)
            close(session->socket);
        free(session);
        context.ng_session = NULL;
    }
    close(epoll_fd);

restore:
    use_dns_proxy = 0;
    atomic_store(&wg_required, 1);
}

static void test_selected_route_fast_path(void) {
    _Alignas(struct iphdr) uint8_t packet[256];
    reset_fakes();
    jint override = 10999;
    set_route_uids(&override, 1, 1, 0);
    bridge_route_calls = 0;
    size_t length = make_tcp(packet, 42006, 1, 0, 0, NULL, 0);
    run(packet, length);
    CHECK(bridge_route_calls == 1, "SYN resolves the selected-app route once");

    length = make_tcp(packet, 42006, 0, 1, 1, (const uint8_t *) "data", 4);
    run(packet, length);
    run(packet, length);
    CHECK(uid_calls == 1 && bridge_route_calls == 1 && policy_calls == 1,
          "cached TCP packets avoid both Android ownership and bridge route lookups");

    // Change this app's route and block verdict together. Retaining its owner
    // must not preserve either the old route or the old allow verdict.
    override = 10042;
    set_route_uids(&override, 1, 1, 0);
    configured_uid = 0;
    policy_allowed = 0;
    run(packet, length);
    CHECK(last_policy_uid == 10042 && uid_calls == 1 && bridge_route_calls > 1,
          "policy refresh re-evaluates the retained owner's new route");
    CHECK(policy_calls == 2 && wireguard_writes == 3 && rst_writes == 1,
          "new deny verdict stops an established connection before forwarding");
    int tunnel = 1, known = 0;
    struct iphdr *ip = (struct iphdr *) packet;
    CHECK(route_flow_lookup(4, IPPROTO_TCP, &ip->saddr, 42006, &ip->daddr, 443,
                            &tunnel, &known) && !tunnel && known,
          "new direct route replaces the old tunnel route after refresh");
    int calls_before = bridge_route_calls;
    run(packet, length);
    CHECK(bridge_route_calls == calls_before && policy_calls == 2 && uid_calls == 1,
          "cached denied packets also avoid repeated route and owner lookups");
    clear_route_uids();
}

static void set_destination(uint8_t *packet, const char *destination) {
    inet_pton(AF_INET, destination, &((struct iphdr *) packet)->daddr);
}

static void set_destination_port(uint8_t *packet, uint16_t port) {
    ((struct udphdr *) (packet + sizeof(struct iphdr)))->dest = htons(port);
}

// A profile that routes only the home LAN: everything else takes the filtered
// direct path instead of being handed to WireGuard, which would drop it.
static void test_split_tunnel_routes_outside_allowed_ips_direct(void) {
    _Alignas(struct iphdr) uint8_t packet[256];
    const uint8_t opaque[] = {0x17, 0x03, 0x03, 0x00, 0x01, 0x7f};

    reset_fakes();
    bridge_split = 1;
    expect_direct = 1;

    size_t length = make_udp(packet, 41100, opaque, sizeof(opaque));
    set_destination(packet, "1.1.1.1");
    run(packet, length);
    CHECK(wireguard_writes == 0 && direct_calls == 1 && policy_calls == 1,
          "UDP outside AllowedIPs is filtered and leaves directly");
    run(packet, length);
    CHECK(wireguard_writes == 0 && direct_calls == 2 && policy_calls == 2,
          "a cached route never reuses a tunnel verdict for a direct flow");

    length = make_udp(packet, 41101, opaque, sizeof(opaque));
    set_destination(packet, "192.168.178.1");
    run(packet, length);
    CHECK(wireguard_writes == 1 && direct_calls == 2,
          "UDP inside AllowedIPs still takes the tunnel");

    length = make_udp(packet, 41102, opaque, sizeof(opaque));
    set_destination(packet, "192.168.178.99");
    set_destination_port(packet, 53);
    run(packet, length);
    CHECK(wireguard_writes == 2 && direct_calls == 2,
          "DNS to a resolver inside AllowedIPs takes the tunnel");

    length = make_udp(packet, 41103, opaque, sizeof(opaque));
    set_destination(packet, "9.9.9.9");
    set_destination_port(packet, 53);
    run(packet, length);
    CHECK(wireguard_writes == 2 && direct_calls == 3,
          "DNS to a resolver outside AllowedIPs leaves directly");

    length = make_tcp(packet, 42100, 1, 0, 0, NULL, 0);
    run(packet, length);
    CHECK(wireguard_writes == 2 && direct_calls == 4,
          "a TCP SYN outside AllowedIPs leaves directly");

    length = make_tcp(packet, 42101, 1, 0, 0, NULL, 0);
    set_destination(packet, "192.168.178.1");
    run(packet, length);
    CHECK(wireguard_writes == 3 && direct_calls == 4,
          "a TCP SYN inside AllowedIPs takes the tunnel");

    length = make_tcp6(packet, 42102, 1, 0, 0, NULL, 0);
    run(packet, length);
    CHECK(wireguard_writes == 3 && direct_calls == 5,
          "IPv6 outside AllowedIPs leaves directly");

    // Back to a full tunnel: nothing may leave directly any more.
    bridge_split = 0;
    expect_direct = 0;
    length = make_udp(packet, 41104, opaque, sizeof(opaque));
    set_destination(packet, "1.1.1.1");
    run(packet, length);
    CHECK(wireguard_writes == 4 && direct_calls == 5,
          "full tunnel hands every destination to WireGuard again");
}

// Secure DNS redirects TCP port 53 as well as UDP. A resolver running as root
// must get the same forwarding decision as any other app.
static void test_root_tcp_dns_is_redirected(void) {
    _Alignas(struct iphdr) uint8_t packet[256];

    reset_fakes();
    bridge_split = 1; // the destination is outside the tunnel, so it leaves directly
    expect_direct = 1;
    configured_uid = 0;
    last_tcp_redirect = NULL;
    strcpy(allowed_empty.raddr, "127.0.0.1");
    allowed_empty.rport = 5353;

    size_t length = make_tcp(packet, 42200, 1, 0, 0, NULL, 0);
    ((struct tcphdr *) (packet + sizeof(struct iphdr)))->dest = htons(53);
    run(packet, length);
    CHECK(policy_calls == 1 && last_policy_uid == 0,
          "a root TCP DNS connection consults the policy");
    CHECK(direct_calls == 1 && last_tcp_redirect == &allowed_empty,
          "a root TCP DNS connection receives the DNS redirect");

    policy_allowed = 0;
    length = make_tcp(packet, 42201, 1, 0, 0, NULL, 0);
    ((struct tcphdr *) (packet + sizeof(struct iphdr)))->dest = htons(53);
    run(packet, length);
    CHECK(policy_calls == 2 && direct_calls == 1,
          "a denied root TCP DNS connection is not forwarded");

    memset(&allowed_empty, 0, sizeof(allowed_empty));
    reset_fakes();
}

int main(void) {
    memset(&context, 0, sizeof(context));
    memset(&args, 0, sizeof(args));
    args.ctx = &context;
    args.fwd53 = 1;
    args.rcode = 3;
    context.sdk = 29;
    CHECK(atomic_load_explicit(&wg_required, memory_order_acquire) == 1,
          "WireGuard is required for the production-bound fixture");
    CHECK(route_default_is_tunnel() == 1, "the fixture starts with the default tunnel route");

    test_tcp_revalidation_and_fresh_syn();
    test_tcp_unknown_owner_fails_closed_then_recovers();
    test_ipv6_tcp_owner_revalidation();
    test_root_and_fresh_syn_owner_rules();
    test_udp_policy_invalidation_and_negative_state();
    test_closed_udp_dns_reapplies_redirect();
    test_selected_route_fast_path();
    test_split_tunnel_routes_outside_allowed_ips_direct();
    test_root_tcp_dns_is_redirected();
    if (failures != 0)
        return 1;
    puts("ip_flow_policy_test: all tests passed");
    return 0;
}
