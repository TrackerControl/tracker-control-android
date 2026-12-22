package net.kollnig.missioncontrol.vpn;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.StringRes;

import net.kollnig.missioncontrol.R;
import net.kollnig.missioncontrol.wg.WgEgress;
import net.kollnig.missioncontrol.wg.WgProfileManager;

/** Shared by the VPN tab and the WireGuard settings screen. */
public final class VpnStatus {
    private VpnStatus() {}

    public static String summary(Context context, SharedPreferences prefs) {
        String config = prefs.getString(WgProfileManager.PREF_WG_CONFIG, "");
        WgEgress engine = WgEgress.INSTANCE;
        String error = engine.getLastError();
        boolean running = engine.isRunningFor(config);
        int label = label(prefs.getBoolean("wg_enabled", false), !config.isEmpty(),
                prefs.getBoolean("enabled", false), error, running,
                running ? engine.latestHandshakeMillisOrNull() : null);
        return label == R.string.summary_wg_status_blocked
                ? context.getString(label, error) : context.getString(label);
    }

    @StringRes
    static int label(boolean enabled, boolean configured, boolean protectionEnabled,
                     String error, boolean running, Long handshake) {
        if (!enabled)
            return R.string.summary_wg_status_off;
        if (!configured)
            return R.string.summary_wg_status_missing_config;
        if (!protectionEnabled)
            return R.string.vpn_status_disconnected;
        if (error != null && !error.isEmpty())
            return R.string.summary_wg_status_blocked;
        if (!running)
            return R.string.summary_wg_status_starting;
        // WireGuard handshakes lazily on the first packet.
        return handshake != null && handshake > 0
                ? R.string.summary_wg_status_connected : R.string.summary_wg_status_handshaking;
    }
}
