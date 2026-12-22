package eu.faircode.netguard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.widget.FrameLayout;

import net.kollnig.missioncontrol.R;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.util.Collections;

@RunWith(RobolectricTestRunner.class)
public class AdapterRuleTest {
    private static final String PACKAGE = "com.example.app";

    private Context context;
    private Rule rule;
    private AdapterRule adapter;
    private AdapterRule.ViewHolder holder;

    @Before
    public void setUp() {
        context = new ContextThemeWrapper(
                RuntimeEnvironment.getApplication(), R.style.AppThemeRed_NoActionBar);

        PackageInfo info = new PackageInfo();
        info.packageName = PACKAGE;
        info.applicationInfo = new ApplicationInfo();
        // A built-in UID keeps the constructor away from the database.
        info.applicationInfo.uid = 1013;
        rule = ReflectionHelpers.callConstructor(Rule.class,
                ClassParameter.from(DatabaseHelper.class, null),
                ClassParameter.from(PackageInfo.class, info),
                ClassParameter.from(Context.class, context));

        ReflectionHelpers.setStaticField(Rule.class, "trackerCountsPastWeek", Collections.emptyMap());
        adapter = new AdapterRule(context, null);
        adapter.set(Collections.singletonList(rule));
        holder = adapter.onCreateViewHolder(new FrameLayout(context), 0);
    }

    @Test
    public void rebindingFollowsProtectionChangesMadeOutsideTheList() {
        adapter.onBindViewHolder(holder, 0);
        assertEquals(View.GONE, holder.ivException.getVisibility());

        setProtection("tracker_protect", false);
        assertException(R.string.app_state_trackers_allowed);

        setProtection("apply", false);
        assertException(R.string.app_bypasses_trackercontrol);

        setProtection("apply", true);
        setProtection("tracker_protect", true);
        adapter.onBindViewHolder(holder, 0);
        assertEquals(View.GONE, holder.ivException.getVisibility());
    }

    private void setProtection(String store, boolean value) {
        context.getSharedPreferences(store, Context.MODE_PRIVATE)
                .edit().putBoolean(PACKAGE, value).commit();
    }

    private void assertException(int label) {
        adapter.onBindViewHolder(holder, 0);
        assertEquals(View.VISIBLE, holder.ivException.getVisibility());
        assertTrue(holder.ivException.getContentDescription().toString()
                .contains(context.getString(label)));
    }
}
