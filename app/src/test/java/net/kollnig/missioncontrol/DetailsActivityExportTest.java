package net.kollnig.missioncontrol;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.widget.PopupMenu;
import android.view.View;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowToast;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class DetailsActivityExportTest {
    public static class TestActivity extends DetailsActivity {
        Intent launched;
        int request;
        boolean missing;

        @Override
        public void startActivityForResult(Intent intent, int requestCode) {
            if (missing)
                throw new ActivityNotFoundException();
            launched = intent;
            request = requestCode;
        }
    }

    @Test
    public void launchesDocumentPicker() {
        TestActivity activity = Robolectric.buildActivity(TestActivity.class).get();
        assertTrue(activity.onOptionsItemSelected(new PopupMenu(activity, new View(activity))
                .getMenu().add(0, R.id.action_export_csv, 0, "Export")));
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, activity.launched.getAction());
        assertTrue(activity.launched.hasCategory(Intent.CATEGORY_OPENABLE));
        assertEquals(10, activity.request);
    }

    @Test
    public void missingPickerShowsFeedback() {
        TestActivity activity = Robolectric.buildActivity(TestActivity.class).get();
        activity.missing = true;
        assertTrue(activity.onOptionsItemSelected(new PopupMenu(activity, new View(activity))
                .getMenu().add(0, R.id.action_export_csv, 0, "Export")));
        assertEquals(activity.getString(R.string.msg_no_file_manager_export), ShadowToast.getTextOfLatestToast());
    }
}
