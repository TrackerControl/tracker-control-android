package net.kollnig.missioncontrol.vpn;

import net.kollnig.missioncontrol.R;

import org.junit.Test;

import static net.kollnig.missioncontrol.vpn.VpnStatus.label;
import static org.junit.Assert.assertEquals;

public class VpnStatusTest {
    @Test
    public void disabledOrUnconfiguredIgnoresOldTunnel() {
        assertEquals(R.string.summary_wg_status_off, label(false, true, true, null, true, 10L));
        assertEquals(R.string.summary_wg_status_missing_config, label(true, false, true, null, true, 10L));
        assertEquals(R.string.vpn_status_disconnected, label(true, true, false, null, true, 10L));
    }

    @Test
    public void onlySuccessfulHandshakeForCurrentProfileCounts() {
        assertEquals(R.string.summary_wg_status_starting, label(true, true, true, null, false, 10L));
        assertEquals(R.string.summary_wg_status_handshaking, label(true, true, true, null, true, null));
        assertEquals(R.string.summary_wg_status_handshaking, label(true, true, true, null, true, 0L));
        assertEquals(R.string.summary_wg_status_connected, label(true, true, true, null, true, 10L));
    }

    @Test
    public void failureOverridesRunningEngineAndPriorHandshake() {
        assertEquals(R.string.summary_wg_status_blocked, label(true, true, true, "failed", false, null));
        assertEquals(R.string.summary_wg_status_blocked, label(true, true, true, "failed", true, 10L));
    }
}
