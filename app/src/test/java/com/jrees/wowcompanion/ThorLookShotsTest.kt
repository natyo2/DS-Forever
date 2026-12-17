package com.jrees.wowcompanion

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.KeyEvent
import android.view.View
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * THOR SCREEN FORK: THE START SCREENS IN THOR SCREEN'S LOOK, DRAWN OFF THE DEVICE ([ThorLook]): the checks on the top, the chooser on
 * the bottom. The checks always run; the pictures are written only when THOR_SHOTS_DIR is set, e.g.
 *   THOR_SHOTS_DIR=C:/tmp/thor-shots gradlew :app:testModernDebugUnitTest --tests "*ThorLookShotsTest*"
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ThorLookShotsTest {
    private val out: File? = System.getenv("THOR_SHOTS_DIR")?.let { File(it) }
    private val ctx get() = RuntimeEnvironment.getApplication()

    private val passed = SetupFlow.Inputs(path = "/storage/emulated/0/WoW Forever", folderFound = true, loginSaved = true,
        art = SetupFlow.Art.READY, artPercent = 100, addonsInstalled = true, client = "1.60.1.70634 (up to date)",
        appLine = "DS Forever 1.0.56: up to date", maps = false)

    @Before fun start() { ThorLook.on = true; Theme.init(ctx, reread = true) }
    @After fun end() {
        SetupBridge.publish(null); ModeBridge.reset(); ModeBridge.streamer = null
        ThorLook.on = false; Theme.init(ctx, reread = true)
    }

    private fun render(v: View, w: Int, h: Int): Bitmap {
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, w, h)
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b))
        return b
    }

    private fun device(top: Bitmap, bottom: Bitmap, file: File, scale: Float = 0.5f) {
        val b = Bitmap.createBitmap((1920 * scale).toInt(), ((1080 + 140 + 1080) * scale).toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.rgb(40, 40, 44))
        val p = Paint(Paint.FILTER_BITMAP_FLAG)
        c.drawBitmap(top, null, android.graphics.RectF(0f, 0f, 1920 * scale, 1080 * scale), p)
        c.drawBitmap(bottom, null, android.graphics.RectF((1920 - 1240) / 2f * scale, 1220f * scale, (1920 + 1240) / 2f * scale, 2300f * scale), p)
        file.parentFile?.mkdirs()
        file.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun theRowsAreTheGamesOwnOnly() {
        val rows = SetupFlow.terse(SetupFlow.checks(passed)).map { it.label }
        assertEquals(listOf("Game folder", "Battle.net login", "Game art", "Client build"), rows)
    }

    @Test fun streamingIsTheAppsOwnAndTheChooserStays() {
        var asked = 0
        ModeBridge.streamer = { asked++ }
        ModeBridge::class.java.getDeclaredField("route").apply { isAccessible = true }.set(ModeBridge, StartMode.Route.Chooser)
        ModeBridge.pick(StartMode.Mode.STREAM)
        assertEquals(1, asked)
        assertEquals(StartMode.Route.Chooser, ModeBridge.route)
        ModeBridge.pick(StartMode.Mode.LOCAL)
        assertEquals(1, asked)
        assertTrue(ModeBridge.route is StartMode.Route.Into)
    }

    @Test fun shots() {
        assertEquals(ThemePresets.THOR, Theme.cur)
        ModeBridge::class.java.getDeclaredField("route").apply { isAccessible = true }.set(ModeBridge, StartMode.Route.Chooser)
        SetupBridge.publish(passed)
        val top = render(LoadingTopView(ctx), 1920, 1080)
        val chooser = ChooserPanel(ctx).also { it.update() }
        assertEquals(View.VISIBLE, chooser.visibility)
        val bottom = render(chooser, 1240, 1080)
        // the ground is Thor Screen's ink, not a picture of the game
        assertEquals(Theme.ink, top.getPixel(8, 8))
        assertEquals(Theme.ink, bottom.getPixel(8, 8))
        val d = out ?: return
        device(top, bottom, File(d, "T1_chooser.png"))
        chooser.key(KeyEvent.KEYCODE_DPAD_RIGHT, true)
        device(top, render(chooser, 1240, 1080), File(d, "T2_chooser_streaming.png"))
        StartMenu.open = true
        device(top, render(chooser, 1240, 1080), File(d, "T3_menu.png"))
        StartMenu.open = false
        device(top, render(StartView(ctx).also { it.line = "Waiting for the game." }, 1240, 1080), File(d, "T4_waiting.png"))
    }
}
