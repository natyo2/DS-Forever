package app.thorscreen

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowManager
import java.lang.ref.WeakReference

/**
 * THIS APP'S OWN ACTIVITY ON THE BOTTOM SCREEN WHILE THE GAME IS UP (2026-12-16). The bottom screen's page is a presentation window
 * over the Thor's own bottom-screen home (launcher3's SecondaryDisplayLauncher), and that home was the screen's only activity. In
 * a sweep of the low-memory killer (15:47:38-51, 120 kills) the launcher died twice within two seconds; Android then dropped its
 * home, started a new one and brought it to the front (15:47:50.995), the game's activity lost "top resumed" (.997), this process
 * went from oom adj 0 to 50 - the killer's floor - and was killed 18 ms later (.015). The same adj 50 stands in the records of
 * 20:18, 02:05 and 06:23.
 *
 * With this activity over that home, the home is not the bottom screen's top activity: its process dying starts nothing there,
 * and whichever screen is in front, the top activity is this app's. A black, empty window under the page that takes no key and no
 * touch (the game's window keeps the pad and the keys).
 */
class BottomHold : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        setContentView(View(this).apply { setBackgroundColor(Color.BLACK) })
        current = WeakReference(this)
        Log.i(TAG, "bottom hold: up on display ${display?.displayId}")
        if (!wanted) finish()
    }

    override fun onDestroy() {
        if (current?.get() === this) current = null
        Log.i(TAG, "bottom hold: gone")
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {}

    companion object {
        private const val TAG = "ThorScreen"
        private var current: WeakReference<BottomHold>? = null
        @Volatile private var wanted = false

        /** the game is up: onto the bottom screen (a screen for presentations other than [from]'s own); nothing without one */
        fun up(from: Activity?) {
            wanted = true
            if (from == null || current?.get() != null) return
            try {
                val own = from.display?.displayId
                val dm = from.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                val to = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull { it.isValid && it.displayId != own }
                    ?: run { Log.i(TAG, "bottom hold: no second screen"); return }
                val go = Intent(from, BottomHold::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                from.startActivity(go, ActivityOptions.makeBasic().setLaunchDisplayId(to.displayId).toBundle())
                Log.i(TAG, "bottom hold: asked for display ${to.displayId}")
            } catch (t: Throwable) {
                Log.w(TAG, "bottom hold: not started: $t")
            }
        }

        /** the game screen went */
        fun down() {
            wanted = false
            runCatching { current?.get()?.finish() }
        }
    }
}
