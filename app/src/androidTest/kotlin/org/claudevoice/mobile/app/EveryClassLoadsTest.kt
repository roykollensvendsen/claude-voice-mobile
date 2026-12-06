package org.claudevoice.mobile.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dalvik.system.DexFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Every class of the app's own loads on Android (#149). The unit tests run on the laptop's Java,
 * which accepts things Android refuses: a regex flag Android's engine refuses passed them all and
 * crashed the text-message receiver on a phone's first message (#147). Loading a class runs its
 * static set-up, where such a pattern is compiled, so loading every one here finds it. Only the
 * scheduled emulator job runs this (ADR-CVM-012).
 */
@RunWith(AndroidJUnit4::class)
class EveryClassLoadsTest {
    @Test
    fun everyClassOfTheAppsOwnLoadsOnAndroid() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        // DexFile is deprecated for loading code, but it is still the way to list an app's classes.
        @Suppress("DEPRECATION")
        val names = DexFile(app.packageCodePath).entries().toList().filter { it.startsWith(OURS) }
        assertTrue("the list of classes is wrong, not the code: $names", "$OURS.app.App" in names)
        // App sits in the first dex file; each plugin's Entry may sit in another. A dex file left out
        // of the list would hide its classes, so every plugin this build picked must be found.
        val unlisted = BUILT_PLUGINS.map { (plugin) -> "$OURS.plugins.$plugin.Entry" }.filterNot { it in names }
        assertEquals("these plugins' classes are missing from the list", emptyList<String>(), unlisted)
        val refused = names.mapNotNull { name -> refusal(name, app.classLoader) }
        assertEquals(emptyList<String>(), refused)
    }

    // Any failure to load counts, an Error included: that is what a refused pattern throws.
    @Suppress("TooGenericExceptionCaught")
    private fun refusal(name: String, loader: ClassLoader): String? = try {
        Class.forName(name, true, loader)
        null
    } catch (failed: Throwable) {
        "$name: $failed, caused by ${failed.cause}"
    }

    private companion object {
        const val OURS = "org.claudevoice.mobile"
    }
}
