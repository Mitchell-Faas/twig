package com.twig.app.ui

import android.app.Application
import android.content.Intent
import android.provider.Settings
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import androidx.test.core.app.ApplicationProvider
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlayerDimmingTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scheme = "dimming-test"
    private lateinit var controller: ActivityController<MediaPlayerActivity>
    private val activity get() = controller.get()
    private val window get() = activity.window.attributes.screenBrightness

    @Before fun setup() {
        FsRegistry.register(object : com.twig.core.FileSystem by LocalFileSystem() {
            override val scheme = this@PlayerDimmingTest.scheme
            override fun list(dir: XFile) = emptyList<XFile>()
            override fun openRandom(file: XFile) = throw java.io.IOException("not in this test")
        })
        controller = Robolectric.buildActivity(MediaPlayerActivity::class.java,
            Intent(app, MediaPlayerActivity::class.java)
                .putExtra("scheme", scheme).putExtra("path", "/movie.mp4").putExtra("name", "movie.mp4")).create()
    }

    @After fun cleanup() {
        controller.destroy()
        FsRegistry.unregister(scheme)
    }

    private fun system(value: Int) =
        Settings.System.putInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)

    /** What the brightness gesture leaves behind. */
    private fun swiped(value: Float) {
        ReflectionHelpers.setField(activity, "userBrightness", value)
        activity.window.attributes = activity.window.attributes.apply { screenBrightness = value }
    }

    private fun dim() = ReflectionHelpers.getField<Runnable>(activity, "dimRunnable").run()
    private fun wake() { ReflectionHelpers.callInstanceMethod<Unit>(activity, "wakeScreen") }

    @Test fun `a bright screen dims and returns to the system brightness`() {
        system(200)
        dim()
        assertEquals(0.05f, window, 0f)
        wake()
        assertEquals(BRIGHTNESS_OVERRIDE_NONE, window, 0f)
    }

    @Test fun `a system brightness below the dimmed value is kept`() {
        system(4)
        dim()
        assertEquals(4 / 255f, window, 0f)
        wake()
        assertEquals(BRIGHTNESS_OVERRIDE_NONE, window, 0f)
    }

    @Test fun `a swiped brightness below the dimmed value is kept`() {
        system(200)
        swiped(0.02f)
        dim()
        assertEquals(0.02f, window, 0f)
        wake()
        assertEquals(0.02f, window, 0f)
    }

    @Test fun `a swiped brightness counts instead of a darker system one`() {
        system(4)
        swiped(0.6f)
        dim()
        assertEquals(0.05f, window, 0f)
        wake()
        assertEquals(0.6f, window, 0f)
    }
}
