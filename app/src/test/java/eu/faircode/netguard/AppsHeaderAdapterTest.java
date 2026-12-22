package eu.faircode.netguard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.content.Intent;
import android.view.View;
import android.widget.FrameLayout;

import net.kollnig.missioncontrol.R;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public class AppsHeaderAdapterTest {
    @Test
    public void showsTheModeAndOpensTheBlockingModeChoice() {
        Activity activity = Robolectric.buildActivity(Activity.class).get();
        activity.setTheme(R.style.AppThemeRed_NoActionBar);
        AppsHeaderAdapter adapter = new AppsHeaderAdapter();
        adapter.setMode(R.string.blocking_mode_strict);
        adapter.setEnabled(false);

        AppsHeaderAdapter.ViewHolder holder =
                adapter.onCreateViewHolder(new FrameLayout(activity), 0);
        adapter.onBindViewHolder(holder, 0);

        assertEquals("Default blocking: Strict", holder.mode.getText().toString());
        assertEquals(View.VISIBLE, holder.disabled.getVisibility());

        holder.mode.performClick();
        Intent started = shadowOf(activity).getNextStartedActivity();
        assertEquals(ActivitySettings.class.getName(), started.getComponent().getClassName());
        assertTrue(started.getBooleanExtra(ActivitySettings.EXTRA_CHOOSE_BLOCKING_MODE, false));
    }
}
