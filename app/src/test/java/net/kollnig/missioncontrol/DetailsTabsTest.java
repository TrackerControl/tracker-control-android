package net.kollnig.missioncontrol;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.content.Intent;
import android.os.Looper;

import androidx.viewpager2.widget.ViewPager2;
import androidx.work.Configuration;
import androidx.work.testing.SynchronousExecutor;
import androidx.work.testing.WorkManagerTestInitHelper;

import com.google.android.material.tabs.TabLayout;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.android.controller.ActivityController;

import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class DetailsTabsTest {
    @Test
    public void visitsDataRightsAndCountries() {
        Context context = RuntimeEnvironment.getApplication();
        WorkManagerTestInitHelper.initializeTestWorkManager(context,
                new Configuration.Builder().setExecutor(new SynchronousExecutor()).build());
        Intent intent = new Intent(context, DetailsActivity.class)
                .putExtra(DetailsActivity.INTENT_EXTRA_APP_PACKAGENAME, context.getPackageName())
                .putExtra(DetailsActivity.INTENT_EXTRA_APP_UID, context.getApplicationInfo().uid)
                .putExtra(DetailsActivity.INTENT_EXTRA_APP_NAME, "Test");
        try (ActivityController<DetailsActivity> controller =
                     Robolectric.buildActivity(DetailsActivity.class, intent).setup()) {
            int[] views = {R.id.composeTrackers, R.id.composeActions, R.id.composeCountries};
            for (int page : new int[]{1, 2, 0, 2, 1, 0}) {
                ViewPager2 pager = controller.get().findViewById(R.id.view_pager);
                TabLayout tabs = controller.get().findViewById(R.id.tabs);
                tabs.getTabAt(page).select();
                shadowOf(Looper.getMainLooper()).idleFor(1500, TimeUnit.MILLISECONDS);
                assertEquals(page, pager.getCurrentItem());
                assertNotNull(pager.findViewById(views[page]));
                if (page == 2)
                    controller.recreate();
            }
        }
    }
}
