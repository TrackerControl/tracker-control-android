package net.kollnig.missioncontrol;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import android.content.Context;

import androidx.preference.PreferenceManager;

import net.kollnig.missioncontrol.data.BlockingMode;
import net.kollnig.missioncontrol.data.TrackerList;
import net.kollnig.missioncontrol.details.CountriesFragment;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.util.Map;

import eu.faircode.netguard.DatabaseHelper;
import eu.faircode.netguard.ServiceSinkhole;

@RunWith(RobolectricTestRunner.class)
public class CountriesLookupTest {
    @Test
    public void missingGeoIpEntryDoesNotHideLaterCountries() {
        Context context = RuntimeEnvironment.getApplication();
        PreferenceManager.getDefaultSharedPreferences(context).edit()
                .putString(BlockingMode.PREF_BLOCKING_MODE, BlockingMode.MODE_STANDARD).commit();
        TrackerList.reloadTrackerData(context);
        // Literal addresses exercise the bundled GeoIP database without DNS.
        for (String address : new String[]{"127.0.0.1", "8.8.8.8"}) {
            ServiceSinkhole.mapHostsBlocked.put(address, true);
            assertNotNull(TrackerList.findTracker(address));
            DatabaseHelper.getInstance(context).getWritableDatabase().execSQL(
                    "INSERT INTO access(uid, version, protocol, daddr, dport, time, block) " +
                            "VALUES(123, 4, 6, ?, 443, 1, 1)", new Object[]{address});
        }

        Map<String, Integer> counts = ReflectionHelpers.callInstanceMethod(
                CountriesFragment.newInstance(123), "getHostCountriesCount",
                ClassParameter.from(Context.class, context), ClassParameter.from(int.class, 123));
        assertEquals(Integer.valueOf(1), counts.get("US"));
    }
}
