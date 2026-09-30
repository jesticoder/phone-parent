package com.phoneparent

import android.content.ComponentName
import android.content.pm.PackageManager
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Regression test for the debug screen's task affinity. Without its own `taskAffinity`,
 * `MainActivity` shares the package's default affinity with `LauncherActivity`'s HOME task, so
 * once that task exists, `am start -n com.phoneparent/.MainActivity` folds it straight in:
 * Home becomes a no-op and Back only pops back within the same task (confirmed on the emulator,
 * see AGENTS.md's LauncherActivity section). This reads the real merged manifest via
 * Robolectric's PackageManager, so it fails if the affinity is ever removed.
 */
@RunWith(RobolectricTestRunner::class)
class MainActivityManifestTest {

    @Test
    fun `MainActivity has its own task affinity, distinct from the package default`() {
        val context = RuntimeEnvironment.getApplication()
        val pm = context.packageManager

        val mainInfo = pm.getActivityInfo(ComponentName(context, MainActivity::class.java), PackageManager.GET_META_DATA)
        val launcherInfo = pm.getActivityInfo(
            ComponentName(context, LauncherActivity::class.java),
            PackageManager.GET_META_DATA
        )

        // The package default affinity (unset taskAffinity) equals the package name.
        assertNotEquals(context.packageName, mainInfo.taskAffinity)
        assertNotEquals(launcherInfo.taskAffinity, mainInfo.taskAffinity)
    }
}
