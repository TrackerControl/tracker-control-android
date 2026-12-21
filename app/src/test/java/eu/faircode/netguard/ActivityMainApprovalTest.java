package eu.faircode.netguard;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.widget.CompoundButton;

import androidx.preference.PreferenceManager;

import net.kollnig.missioncontrol.ActivityOnboarding;
import net.kollnig.missioncontrol.R;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowVpnService;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class ActivityMainApprovalTest {
    @Test
    public void approvalEnablesOnceAcrossRecreationAndNewIntents() {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        prefs.edit().putInt("onboarding_version", ActivityOnboarding.ONBOARDING_VERSION)
                .putBoolean("enabled", false).commit();
        ShadowVpnService.setPrepareResult(null);
        Intent approve = new Intent(context, ActivityMain.class).putExtra(ActivityMain.EXTRA_APPROVE, true);
        try (ActivityController<ActivityMain> controller =
                     Robolectric.buildActivity(ActivityMain.class, new Intent(approve)).setup()) {
            assertTrue(prefs.getBoolean("enabled", false));
            controller.recreate();
            assertTrue(prefs.getBoolean("enabled", false));
            controller.newIntent(new Intent(approve));
            assertTrue(prefs.getBoolean("enabled", false));
            assertFalse(controller.get().getIntent().hasExtra(ActivityMain.EXTRA_APPROVE));

            // Simulate the system restoring the original intent after a manual stop.
            CompoundButton toggle = controller.get().findViewById(R.id.swEnabled);
            toggle.setChecked(false);
            controller.get().getIntent().putExtra(ActivityMain.EXTRA_APPROVE, true);
            controller.recreate();
            assertFalse(prefs.getBoolean("enabled", true));
            controller.newIntent(new Intent(approve));
            assertTrue(prefs.getBoolean("enabled", false));
        }
    }
}
