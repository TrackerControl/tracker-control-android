package net.kollnig.missioncontrol;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowToast;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29)
public class TimelineHomeScreenTest {
    @Test
    public void opensHomeInAnotherTask() {
        Context context = RuntimeEnvironment.getApplication();
        TimelineFragment.openHomeScreen(context);

        Intent home = Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity();
        assertEquals(Intent.ACTION_MAIN, home.getAction());
        assertTrue(home.hasCategory(Intent.CATEGORY_HOME));
        assertTrue((home.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0);
    }

    @Test
    public void missingLauncherShowsManualInstructions() {
        assertLaunchFailureHandled(new ActivityNotFoundException());
    }

    @Test
    public void restrictedLauncherShowsManualInstructions() {
        assertLaunchFailureHandled(new SecurityException());
    }

    private void assertLaunchFailureHandled(RuntimeException failure) {
        Context context = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override
            public void startActivity(Intent intent) {
                throw failure;
            }
        };
        TimelineFragment.openHomeScreen(context);
        assertEquals(context.getString(R.string.timeline_home_unavailable), ShadowToast.getTextOfLatestToast());
    }
}
