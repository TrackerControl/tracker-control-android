package eu.faircode.netguard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.content.Intent;
import android.view.View;
import android.widget.FrameLayout;

import net.kollnig.missioncontrol.BuildConfig;
import net.kollnig.missioncontrol.R;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public class AppsHeaderAdapterTest {
    @Test
    public void showsTheModeAndOnlyOffersAChoiceOutsidePlay() {
        Activity activity = Robolectric.buildActivity(Activity.class).get();
        activity.setTheme(R.style.AppThemeRed_NoActionBar);
        AppsHeaderAdapter adapter = new AppsHeaderAdapter();
        boolean play = "play".equals(BuildConfig.FLAVOR);
        adapter.setMode(play ? R.string.blocking_mode_minimal : R.string.blocking_mode_strict);
        adapter.setEnabled(false);

        AppsHeaderAdapter.ViewHolder holder =
                adapter.onCreateViewHolder(new FrameLayout(activity), 0);
        adapter.onBindViewHolder(holder, 0);

        assertEquals(play ? "Default blocking: Minimal" : "Default blocking: Strict",
                holder.mode.getText().toString());
        assertEquals(View.VISIBLE, holder.disabled.getVisibility());

        if (play) {
            assertFalse(holder.mode.isClickable());
            assertFalse(holder.mode.performClick());
            assertNull(shadowOf(activity).getNextStartedActivity());
            return;
        }

        assertTrue(holder.mode.performClick());
        Intent started = shadowOf(activity).getNextStartedActivity();
        assertNotNull(started);
        assertEquals(ActivitySettings.class.getName(), started.getComponent().getClassName());
        assertTrue(started.getBooleanExtra(ActivitySettings.EXTRA_CHOOSE_BLOCKING_MODE, false));
    }
}
