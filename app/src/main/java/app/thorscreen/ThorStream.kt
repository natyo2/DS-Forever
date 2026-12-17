package app.thorscreen

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display

/**
 * THOR SCREEN FORK: STREAMING (the user, 2026-12-17: "Our other Thor Screen app is for streaming, perhaps we should combine the two so
 * that the streaming option here launches our Artemis/Apollo setup"). The chooser's Streaming card and its shortcut come here
 * (ModeBridge.streamer) instead of DS Forever's own Streaming:
 *
 *  - the bottom screen: the Thor Screen app's own activity ([MainActivity], compiled in from the ThorScreen checkout), which shows the
 *    PC service's page and keeps the controller with the streamer;
 *  - the top screen: the streamer (Artemis, else Moonlight), over this app's start screen, which stays as it is underneath.
 *
 * The page's Close ends the bottom activity; leaving Artemis shows the chooser again.
 */
object ThorStream {
    private const val TAG = "ThorScreen"
    /** the top screen's streamer, first installed wins: Artemis (Apollo's client), then Moonlight */
    private val STREAMERS = listOf("com.limelight.noir", "com.limelight", "com.limelight.debug")

    @JvmStatic fun start(ctx: Context) {
        val c = ctx.applicationContext
        val bottom = c.getSystemService(DisplayManager::class.java)?.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            ?.firstOrNull { it.isValid && it.displayId != Display.DEFAULT_DISPLAY }
        if (bottom != null) try {
            c.startActivity(Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
                ActivityOptions.makeCustomAnimation(c, 0, 0).setLaunchDisplayId(bottom.displayId).toBundle())
            Log.i(TAG, "streaming: the PC's page on display ${bottom.displayId}")
        } catch (t: Throwable) { Log.w(TAG, "streaming: the PC's page: ${t.message}") }
        else Log.i(TAG, "streaming: no second screen, the streamer alone")
        val launch = STREAMERS.firstNotNullOfOrNull { p -> runCatching { c.packageManager.getLaunchIntentForPackage(p) }.getOrNull() }
        if (launch == null) { Log.w(TAG, "streaming: no streamer installed (Artemis / Moonlight)"); return }
        try {
            c.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle())
            Log.i(TAG, "streaming: ${launch.`package`} on the top screen")
        } catch (t: Throwable) { Log.w(TAG, "streaming: the streamer: ${t.message}") }
    }

    /** the game starts here (Local): the PC's page, if it is still open on the bottom screen, goes (this app's own page takes its place) */
    @JvmStatic fun stop(ctx: Context) {
        runCatching {
            val am = ctx.getSystemService(ActivityManager::class.java) ?: return
            for (t in am.appTasks) {
                if (t.taskInfo.baseIntent.component?.className == MainActivity::class.java.name) {
                    t.finishAndRemoveTask()
                    Log.i(TAG, "streaming: the PC's page closed (the game starts on this device)")
                }
            }
        }
    }
}
