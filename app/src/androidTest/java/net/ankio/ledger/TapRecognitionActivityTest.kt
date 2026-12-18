package net.ankio.ledger

import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.ui.TapRecognitionActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TapRecognitionActivityTest {
    @Test fun tapRecognitionIsAnExportedLauncherEntryForRegiStar() {
        val context = ApplicationProvider.getApplicationContext<LedgerApp>()
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        val entry = activities.firstOrNull {
            it.activityInfo.name == "net.ankio.ledger.ui.${TapRecognitionActivity::class.java.simpleName}"
        }

        assertNotNull("RegiStar 的「启动应用程序」应能找到「敲击识别」", entry)
        val resolved = requireNotNull(entry)
        assertTrue(resolved.activityInfo.exported)
        assertEquals("敲击识别", resolved.loadLabel(context.packageManager).toString())
    }
}
