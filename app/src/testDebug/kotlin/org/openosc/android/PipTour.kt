package org.openosc.android

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.openosc.android.ui.AppRoot
import org.openosc.android.ui.OpenOscTheme
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** The floating window at a typical picture-in-picture size. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w256dp-h144dp-xhdpi")
class PipTour {
    @get:Rule
    val compose = createComposeRule()

    private val vm = AppViewModel(ApplicationProvider.getApplicationContext())

    @After
    fun tearDown() = vm.disconnect()

    private fun settle(ms: Long) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            Thread.sleep(40)
            ShadowLooper.idleMainLooper()
            compose.waitForIdle()
        }
    }

    private fun run(content: AppViewModel.PipContent, name: String) {
        compose.setContent { OpenOscTheme { AppRoot(vm) } }
        vm.connectDemo()
        settle(3000)
        vm.pipContent.value = content
        vm.setPip(true)
        settle(2500)
        compose.onRoot().captureRoboImage("build/screenshots/$name.png")
    }

    @Test
    fun meter() = run(AppViewModel.PipContent.METER, "50-pip-meter")

    @Test
    fun scope() = run(AppViewModel.PipContent.SCOPE, "51-pip-scope")
}
