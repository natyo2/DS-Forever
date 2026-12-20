package app.thorscreen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import app.gamenative.externaldisplay.IMEInputReceiver
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.jrees.wowcompanion.fork.DsForeverScreen
import com.winlator.xserver.XKeycode
import com.winlator.xserver.XServer
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * THOR SCREEN ON THE THOR ITSELF: the game runs in this launcher's own Wine session (no PC), and the bottom screen shows the ThorScreen
 * page exactly as it does when the game is streamed from the PC.
 *
 *  - The ThorScreen service (the ThorScreen repo's pc/thorscreen.py, unchanged logic) runs inside this app on Python (Chaquopy): it
 *    reads the add-on's lines from the game's Logs/General.log and serves the page on 127.0.0.1:[PORT].
 *  - Where the PC presses keys through Windows, the service calls back here (android/host/thorscreen_host.py -> the @JvmStatic
 *    functions below) and the keys go into the game through the launcher's own X server: the same chords, one tap = one action.
 *  - The page is a WebView over the bottom window while the game screen is up ([gameUp] .. [gameDown]); the window stays NOT focusable
 *    (the controller and the keys stay with the game) except while the page types (its `Thor.typing` bridge).
 *  - The page SHOWS only while the add-on speaks (the character is in the world: [alive]). Before that, and [QUIET_MS] after its last
 *    word (logged out, disconnected), the launcher's own bottom screen is in view: the sign-in and its prompts live there.
 */
object ThorHost {
    private const val TAG = "ThorScreen"
    const val PORT = 47810
    /** nothing is fetched into the game's add-ons by the launcher (QuestieDB, Polestar, its third-party set) */
    const val NO_ADDON_DOWNLOADS = true
    /**
     * THE DEVELOPMENT FOLDER on shared storage, filled from the PC over adb, so a change to the page, the add-on or the service needs no
     * new APK (the user, 2026-12-15: "having to send a 200 megabyte APK on every update is gonna be very slow"). Whatever is there wins
     * over this APK's own copy: `web/` + `data/` (the page; both or neither), `py/` (thorscreen.py and its modules), `addon/ThorScreen`
     * (installed at Play), `pc.txt` ([ThorDebug]), `settings.txt` + `Lossless.dll` ([devSettings]). Absent = the APK's copies.
     */
    val DEV = File(android.os.Environment.getExternalStorageDirectory(), "ThorScreen-dev")

    /**
     * THE GAME'S SCREEN AT 60 HZ WHILE THE GAME IS UP (measured 2026-12-15: 30 game frames doubled to 60 come out in uneven pairs, 8 ms
     * then 25 ms, on a 120 Hz screen and feel like 30; at 60 Hz every frame is 16.7 ms apart). The game's own window asks for the
     * screen's 60 Hz mode of the same size (WindowManager's preferredDisplayModeId: no permission needed) and stops asking when the game
     * goes, so every other app keeps the screen's own rate. Android only follows it while its "min refresh rate" setting is 60 or
     * lower (set once from the PC: settings put system min_refresh_rate 60.0; an app may not write it, tried in 1667).
     */
    private const val GAME_HZ = 60f
    private var rateWindow: java.lang.ref.WeakReference<android.view.Window>? = null
    private fun activityOf(ctx: Context?): android.app.Activity? {
        var c = ctx
        while (c is android.content.ContextWrapper) { if (c is android.app.Activity) return c; c = c.baseContext }
        return null
    }
    private fun refreshGame(ctx: Context) = runCatching {
        val act = activityOf(ctx) ?: error("no activity")
        @Suppress("DEPRECATION")
        val d = if (android.os.Build.VERSION.SDK_INT >= 30) act.display else act.windowManager.defaultDisplay
        val now = d!!.mode
        val mode = d.supportedModes.filter { it.physicalWidth == now.physicalWidth && it.physicalHeight == now.physicalHeight }
            .minByOrNull { Math.abs(it.refreshRate - GAME_HZ) } ?: error("no mode")
        val w = act.window
        w.attributes = w.attributes.apply { preferredDisplayModeId = mode.modeId }
        rateWindow = java.lang.ref.WeakReference(w)
        Log.i(TAG, "the game's screen is asked for ${mode.refreshRate} Hz (mode ${mode.modeId}; it was at ${now.refreshRate})")
    }.onFailure { Log.i(TAG, "refresh rate left alone: ${it.message}") }

    fun refreshBack(ctx: Context) = runCatching {
        rateWindow?.get()?.let { w -> w.attributes = w.attributes.apply { preferredDisplayModeId = 0 } }
        rateWindow = null
    }.onFailure { Log.i(TAG, "refresh rate not put back: ${it.message}") }

    /** the top screen's touch is a click where the finger is, set ONCE per container (the quick menu's switch changes it after) */
    fun touchDefault(ctx: Context, container: com.winlator.container.Container): Boolean {
        val sp = ctx.applicationContext.getSharedPreferences("thorscreen", Context.MODE_PRIVATE)
        val key = "touch-default-" + container.id
        if (sp.getBoolean(key, false)) return false
        runCatching {
            if (!container.isTouchscreenMode) { container.setTouchscreenMode(true); container.saveData() }
            sp.edit().putBoolean(key, true).apply()
            Log.i(TAG, "top-screen touch: direct taps set for container ${container.id}")
        }.onFailure { Log.w(TAG, "top-screen touch: ${it.message}") }
        return true
    }

    /**
     * [DEV]/settings.txt ("key=value" lines), read before every Play: `framegen=on|off`, `multiplier=2..4`, `limit=30|40|60|0` (the
     * launcher's own frame limit; 0 = off); and [DEV]/Lossless.dll (the player's own, from their Lossless Scaling) is taken in when it
     * is not the copy already held. DS Forever's own Settings rows for these sit on its bottom screen, which is not shown here.
     */
    fun devSettings(ctx: Context): String = runCatching {
        val fg = com.jrees.wowcompanion.FrameGen
        fg.init(ctx)
        val said = ArrayList<String>()
        val dll = File(DEV, "Lossless.dll")
        if (dll.isFile && fg.dllFile()?.let { it.isFile && it.length() == dll.length() } != true)
            said += "Lossless.dll: " + dll.inputStream().use { fg.importFrom(it) }
        val f = File(DEV, "settings.txt")
        if (f.isFile) for (line in f.readLines()) {
            val k = line.substringBefore('=').trim().lowercase()
            val v = line.substringAfter('=', "").trim().lowercase()
            when (k) {
                "framegen" -> { fg.enabled = v == "on"; said += "frame generation ${if (fg.enabled) "on" else "off"}" }
                "multiplier" -> v.toIntOrNull()?.let { fg.multiplier = it; said += "x${fg.multiplier}" }
                "limit" -> v.toIntOrNull()?.takeIf { it in fg.LIMITS }?.let { if (fg.fpsLimit != it) fg.askLimit(it); said += "limit $it" }
            }
        }
        if (said.isEmpty()) "" else "Thor Screen settings: " + said.joinToString(", ")
    }.getOrElse { "Thor Screen settings not read: ${it.message}" }.also { if (it.isNotEmpty()) Log.i(TAG, it) }
    /**
     * THE VIDEO MEMORY THE GAME IS TOLD OF, MB (the user, 2026-12-17, after two kills in a full city: graphics memory jumped 2.1 ->
     * 2.7 GB in the last seconds). The launcher says 3072 on this 12 GB Thor; here 2048 (its 8 GB models' figure) unless settings.txt
     * has "vcap=<MB>" (0 = the launcher's own by model). Only what DXVK reports: nothing is refused.
     */
    @JvmStatic fun videoCap(model: Int?): Int? {
        val v = runCatching { File(DEV, "settings.txt").readLines().firstOrNull { it.trim().lowercase().startsWith("vcap=") }
            ?.substringAfter('=')?.trim()?.toIntOrNull() }.getOrNull()
        return when { v == null -> 2048; v <= 0 -> model; else -> v.coerceIn(512, 8192) }
    }

    private const val URL = "http://127.0.0.1:$PORT/"

    private val main = Handler(Looper.getMainLooper())
    /** every key into the game goes through this one thread, in order */
    private val keys = Executors.newSingleThreadExecutor { r -> Thread(r, "thorscreen-keys").apply { isDaemon = true } }
    @Volatile private var xs: XServer? = null
    /** the game is running (between [gameUp] and [gameDown]) */
    fun up(): Boolean = xs != null
    @Volatile private var typer: IMEInputReceiver? = null
    @Volatile private var started = false
    @Volatile private var appCtx: Context? = null
    /** the launcher's own Exit Game (its quick menu's: the game's save is written first), set by the game screen while it is up */
    @Volatile var quitGame: (() -> Unit)? = null
    /** the page's Quit was pressed: once the game screen has gone, the app's windows go too */
    @Volatile private var closeAfter = false
    private var gameAct: java.lang.ref.WeakReference<android.app.Activity>? = null
    private fun closeApp() {
        closeAfter = false
        runCatching { activityOf(pageView?.get()?.context)?.finishAndRemoveTask() }
        runCatching { gameAct?.get()?.finishAndRemoveTask() }
        Log.i(TAG, "quit: the app's windows are closed")
    }
    @Volatile private var aliveAt = 0L
    @Volatile private var hooksAt = 0L
    private var pageView: java.lang.ref.WeakReference<View>? = null
    /** the page goes out of view this long after the add-on's last word (its heartbeat comes well inside 25 s; a long loading screen
     *  must not blink the launcher's screen in) */
    private const val QUIET_MS = 60_000L
    private val watch = object : Runnable {
        override fun run() {
            if (xs == null) return
            if (System.currentTimeMillis() - aliveAt > QUIET_MS) show(false)
            main.postDelayed(this, 10_000)
        }
    }
    private fun show(on: Boolean) {
        val v = pageView?.get() ?: return
        val want = if (on) View.VISIBLE else View.GONE
        if (v.visibility == want) return
        if (!on) runCatching { DsForeverScreen.current?.thorTyping(false) }
        v.visibility = want
        under(v, shown = !on)
        com.jrees.wowcompanion.SetupBridge.holdOff = on         // the launcher's pop-ups hold no pad button while the page covers them
        if (on) runCatching {
            Log.i(TAG, "pad: sign-in ${com.jrees.wowcompanion.SetupBridge.signIn}, notice asking ${com.jrees.wowcompanion.SetupBridge.noticeAsking}")
        }
        Log.i(TAG, if (on) "the page shows (the add-on speaks)" else "the page is out of view (no word from the add-on)")
    }

    /** the launcher's own bottom screen under the page is not drawn while the page covers it (its animations cost the game frames) */
    private fun under(page: View, shown: Boolean) {
        val parent = page.parent as? android.view.ViewGroup ?: return
        for (i in 0 until parent.childCount) parent.getChildAt(i).let { c ->
            if (c !== page && c !is WebView) c.visibility = if (shown) View.VISIBLE else View.INVISIBLE
        }
    }

    // ------------------------------------------------------------------ the game screen comes and goes (main thread)

    /** the launcher's game screen is up with this X server */
    fun gameUp(context: Context, xServer: XServer) {
        xs = xServer
        ThorStream.stop(context)                                // Streaming's page, if still open below: this app's own takes its place
        com.jrees.wowcompanion.MemWatch.timedOff = true
        typer =runCatching { IMEInputReceiver(context, xServer) }.onFailure { Log.w(TAG, "no typer: ${it.message}") }.getOrNull()
        start(context.applicationContext)
        appCtx = context.applicationContext
        gameAct = java.lang.ref.WeakReference(activityOf(context))
        refreshGame(context)
        val shown = runCatching { DsForeverScreen.current?.thorPage { ctx -> page(ctx) } }
            .onFailure { Log.w(TAG, "the page could not be shown: ${it.message}", it) }.getOrNull()
        Log.i(TAG, "game up (bottom window: ${shown ?: "no launcher screen"})")
        main.removeCallbacks(watch); main.postDelayed(watch, 10_000)
        adjWatch()
        // DS Forever's own bottom anchor on the Thor only when settings.txt says "anchor=on" (BottomAnchor.thorToo: it froze the
        // pad here, as 1676's own activity did - "Application does not have a focused window")
        com.jrees.wowcompanion.fork.BottomAnchor.thorToo =
            runCatching { File(DEV, "settings.txt").readLines().any { it.trim() == "anchor=on" } }.getOrDefault(false)
        Log.i(TAG, "bottom anchor on the Thor: ${com.jrees.wowcompanion.fork.BottomAnchor.thorToo}")
        keepTop = runCatching { File(DEV, "settings.txt").readLines().none { it.trim() == "keeptop=off" } }.getOrDefault(true)
        typingNow = false; topNow = true; left = false
        // THE BOTTOM HOLD AGAIN (2026-12-17; 1676's froze the pad because nothing gave the top back - keep-top does now): our own
        // empty activity over the bottom launcher's home, so that home, covered, is not started again in front of the game each
        // time the memory killer takes the launcher (54 + 21 restarts in the sweep of 15:18). Only with "bottomhold=on" in
        // settings.txt. The top is asked back as it comes up; should the game not have it 3 s later, the hold goes again
        val hold = keepTop && runCatching { File(DEV, "settings.txt").readLines().any { it.trim() == "bottomhold=on" } }.getOrDefault(false)
        Log.i(TAG, "bottom hold: ${if (hold) "on" else "off"}")
        if (hold) main.postDelayed({
            if (xs == null) return@postDelayed
            BottomHold.up(gameAct?.get())
            for (ms in listOf(400L, 1_000L, 2_000L)) main.postDelayed({
                gameAct?.get()?.let { a -> if (xs != null && !topNow && !typingNow && !left) takeTop(a, "the bottom hold came up") }
            }, ms)
            main.postDelayed({
                if (xs != null && !topNow && !typingNow && !left) {
                    Log.w(TAG, "bottom hold: the game did not get the top back, the hold goes")
                    runCatching { com.jrees.wowcompanion.MemWatch.note("bottom hold: taken down (the top did not come back)") }
                    BottomHold.down()
                } else runCatching { com.jrees.wowcompanion.MemWatch.note("bottom hold: up, the game on top") }
            }, 3_000)
        }, 1_500)
        // the saved sign-in's file stays for the whole time in the world unless settings.txt says "relogin=off" (NativeLogin.keep)
        com.jrees.wowcompanion.NativeLogin.keepInWorld =
            runCatching { File(DEV, "settings.txt").readLines().none { it.trim() == "relogin=off" } }.getOrDefault(true)
    }

    /**
     * WHAT ANDROID MAKES OF THIS PROCESS WHILE THE GAME IS UP (2026-12-16): in each of the low-memory killer's sweeps that took the
     * game (20:18, 02:05, 06:23) its record has this process at oom adj 50, where a top app has 0 - and a tap on the bottom screen
     * or the launcher dying did not put it there. So every change of the adj is written at once, synced, to
     * /sdcard/WowCompanion/logs/adj.log with the process's importance and whether the game's window has focus: the next sweep's
     * last lines say when it left 0. Four small reads a second on its own thread, a line only on a change.
     */
    @Volatile private var adjThread: Thread? = null
    private fun adjWatch() {
        if (adjThread?.isAlive == true) return
        adjThread = Thread({
            val log = File(android.os.Environment.getExternalStorageDirectory(), "WowCompanion/logs/adj.log")
            val fmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
            var last = ""
            runCatching { if (log.length() > 512_000) log.delete() }
            while (xs != null) {
                runCatching {
                    val adj = File("/proc/self/oom_score_adj").readText().trim()
                    val st = android.app.ActivityManager.RunningAppProcessInfo()
                    android.app.ActivityManager.getMyMemoryState(st)
                    val now = "adj $adj importance ${st.importance} reason ${st.importanceReasonCode} trim ${st.lastTrimLevel}" +
                        " focus ${gameAct?.get()?.hasWindowFocus()}"
                    if (now != last) {
                        last = now
                        log.parentFile?.mkdirs()
                        java.io.FileOutputStream(log, true).use { o ->
                            o.write("${fmt.format(java.util.Date())} $now\n".toByteArray()); o.fd.sync()
                        }
                    }
                }
                try { Thread.sleep(250) } catch (e: InterruptedException) { return@Thread }
            }
        }, "thorscreen-adj").apply { isDaemon = true; start() }
    }

    /**
     * THE TOP SPOT TAKEN BACK (2026-12-16). In every sweep of the low-memory killer that took the game, this process stood at oom
     * adj 50, not a top app's 0: the killer had taken the Thor's bottom launcher, Android started its home again on the bottom
     * screen and made THAT the top resumed activity (15:47:50.995), and 18 ms later this process was gone. The same loss leaves
     * the pad's keys with the bottom screen (the Thor's own brightness menu, 17:40:13). An activity of ours under the page there
     * froze the keys instead (1676, and DS Forever's own bottom anchor in 1677: on the Thor moveTaskToFront gives the top back to
     * nobody). What does give it back, measured from the PC at 18:13 and 18:15 with nothing seen on either screen: the game's
     * own activity started again on its screen - the running one takes the intent, and its screen is the top one again.
     * So: the game up, its activity no longer top resumed, the page not typing -> that start, at once; at most [TOP_N] in
     * [TOP_MS] (never a fight with something that insists). settings.txt's "keeptop=off" leaves it out.
     */
    // (4 in 10 s until 1679: in the sweep of 18:50:31 the killer took the launcher FIVE times, 0.33 s apart; four times the top was
    // back within 11 - 28 ms, the fifth was not asked for and the game was gone 0.4 s later. Now a rate, not a budget: 6 a second
    // at most, for as long as it takes - upstream saw twelve launcher deaths in 15 s on the Duo)
    private const val TOP_N = 6
    private const val TOP_MS = 1_000L
    private val topAsks = ArrayList<Long>()
    @Volatile private var topNow = true
    @Volatile private var typingNow = false
    @Volatile private var keepTop = true

    /** the player left the game's own screen (Home, Recents: [userLeaves]); the top is theirs until they are back */
    @Volatile private var left = false
    private var leftAt = 0L
    private var askedAt = 0L

    @JvmStatic fun topResumed(act: android.app.Activity, top: Boolean) {
        topNow = top
        // back by the player's own doing (not our own start landing a moment after the leave)
        if (top && left && android.os.SystemClock.uptimeMillis() - leftAt > 1_500) left = false
        if (!top) takeTop(act, "the top went elsewhere")
    }

    /**
     * THE PLAYER LEAVES (Home, Recents; 2026-12-16 21:10: Home pressed, and the top was asked back thirteen times in 25 s). The
     * top's loss reaches the activity BEFORE this word, so the start above has gone out already: the task goes back behind
     * what the player asked for, and nothing is asked again until they are back. The bottom launcher's restart and the Thor's
     * own menus never say this (no pause there), so the sweeps' take-back stays as fast as it was.
     */
    @JvmStatic fun userLeaves(act: android.app.Activity) {
        if (xs == null || !keepTop) return
        val now = android.os.SystemClock.uptimeMillis()
        left = true; leftAt = now
        if (now - askedAt < 500) {
            runCatching { act.moveTaskToBack(true) }
            Log.i(TAG, "keep top: the player left, the task goes back behind (asked ${now - askedAt} ms before)")
        } else Log.i(TAG, "keep top: the player left, nothing asked until they are back")
    }

    private fun takeTop(act: android.app.Activity, why: String) {
        if (xs == null || !keepTop || left || typingNow || closeAfter || act.isFinishing || act.isDestroyed) return
        val now = android.os.SystemClock.uptimeMillis()
        askedAt = now
        topAsks.removeAll { now - it > TOP_MS }
        if (topAsks.size >= TOP_N) {
            Log.w(TAG, "keep top: waits ($why; $TOP_N times in ${TOP_MS / 1000} s already)")
            main.postDelayed({ if (!topNow) takeTop(act, "after the wait") }, 200)
            return
        }
        topAsks.add(now)
        try {
            act.startActivity(android.content.Intent(act, act.javaClass).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION or
                android.content.Intent.FLAG_ACTIVITY_NO_USER_ACTION),
                android.app.ActivityOptions.makeBasic().setLaunchDisplayId(act.display?.displayId ?: 0).toBundle())
            Log.i(TAG, "keep top: the game's activity asked back to the top ($why; ${topAsks.size} in ${TOP_MS / 1000} s)")
            runCatching { com.jrees.wowcompanion.MemWatch.note("keep top (Thor): asked back ($why)") }
        } catch (t: Throwable) {
            Log.w(TAG, "keep top: $t")
        }
    }

    /** the game screen went: no keys, and the bottom screen is the launcher's own again */
    fun gameDown() {
        xs = null; typer = null; aliveAt = 0L
        BottomHold.down()
        com.jrees.wowcompanion.SetupBridge.holdOff = false
        appCtx?.let { refreshBack(it) }
        main.removeCallbacks(watch)
        pageView?.get()?.let { under(it, shown = true) }
        quitGame = null
        if (closeAfter) main.postDelayed({ closeApp() }, 1200) else {
            runCatching { DsForeverScreen.current?.thorPage(null) }
            pageView = null
        }
        Log.i(TAG, "game down")
    }

    // ------------------------------------------------------------------ the service (Python, once per process)

    private fun start(app: Context) {
        if (started) return
        started = true
        Thread({
            try {
                val home = unpack(app)
                val data = File(app.filesDir, "thorscreen/data").apply { mkdirs() }
                val root = com.jrees.wowcompanion.GameFiles.gameRoot(app).path
                val log = com.jrees.wowcompanion.GamePaths.log(root)
                if (!Python.isStarted()) Python.start(AndroidPlatform(app))
                val py = Python.getInstance()
                val env = py.getModule("os").get("environ")!!
                fun set(k: String, v: String) { env.callAttr("__setitem__", k, v) }
                set("THORSCREEN_HOME", home.path)
                set("THORSCREEN_DATA", data.path)
                set("THORSCREEN_WOW_LOG", log)
                set("THORSCREEN_PORT", PORT.toString())
                set("THORSCREEN_BIND", "127.0.0.1")
                set("THORSCREEN_ALLOW", "127.0.0.0/8")
                if (File(DEV, "py/thorscreen.py").isFile) {
                    py.getModule("sys").get("path")!!.callAttr("insert", 0, File(DEV, "py").path)
                    Log.i(TAG, "the service comes from $DEV/py")
                }
                Log.i(TAG, "service starting: log $log")
                py.getModule("thorscreen").callAttr("main")          // serves until the process ends
                Log.w(TAG, "the service returned (port $PORT in use?)")
            } catch (t: Throwable) {
                Log.e(TAG, "the service did not start: ${t.message}", t)
            }
            started = false
        }, "thorscreen-service").apply { isDaemon = true }.start()
    }

    /** the page's files and the icon names, out of the APK's assets (thorscreen/web, thorscreen/data) into the app's own files, once per
     *  installed build */
    private fun unpack(app: Context): File {
        if (File(DEV, "web/index.html").isFile && File(DEV, "data").isDirectory) {
            Log.i(TAG, "the page comes from $DEV")
            return DEV
        }
        val home = File(app.filesDir, "thorscreen/home")
        val stamp = File(home, ".stamp")
        val want = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime.toString() }.getOrDefault("0")
        if (stamp.isFile && stamp.readText() == want) return home
        home.deleteRecursively()
        for (dir in listOf("web", "data")) copyAssets(app, "thorscreen/$dir", File(home, dir))
        stamp.writeText(want)
        return home
    }

    internal fun copyAssets(app: Context, from: String, to: File) {
        val names = app.assets.list(from).orEmpty()
        if (names.isEmpty()) {                                           // a file
            to.parentFile?.mkdirs()
            app.assets.open(from).use { i -> to.outputStream().use { o -> i.copyTo(o) } }
        } else {
            to.mkdirs()
            for (n in names) copyAssets(app, "$from/$n", File(to, n))
        }
    }

    // ------------------------------------------------------------------ called by the service (thorscreen_host.py), any thread

    /** the game screen is up in this launcher (the keys can only go to it: the X server has one game) */
    @JvmStatic fun foreground(): Boolean = xs != null

    @JvmStatic fun running(): Boolean = xs != null

    /** WoW's key names (ThorScreen/Keys.lua's POOL) -> the X server's keys. NUMPADDECIMAL has no key here (the add-on is told: Host.lua) */
    private val KEY: Map<String, XKeycode> = HashMap<String, XKeycode>().apply {
        put("NUMPAD0", XKeycode.KEY_KP_0); put("NUMPAD1", XKeycode.KEY_KP_1); put("NUMPAD2", XKeycode.KEY_KP_2)
        put("NUMPAD3", XKeycode.KEY_KP_3); put("NUMPAD4", XKeycode.KEY_KP_4); put("NUMPAD5", XKeycode.KEY_KP_5)
        put("NUMPAD6", XKeycode.KEY_KP_6); put("NUMPAD7", XKeycode.KEY_KP_7); put("NUMPAD8", XKeycode.KEY_KP_8)
        put("NUMPAD9", XKeycode.KEY_KP_9)
        put("NUMPADMULTIPLY", XKeycode.KEY_KP_MULTIPLY); put("NUMPADPLUS", XKeycode.KEY_KP_ADD)
        put("NUMPADMINUS", XKeycode.KEY_KP_SUBTRACT); put("NUMPADDIVIDE", XKeycode.KEY_KP_DIVIDE)
        put("INSERT", XKeycode.KEY_INSERT); put("HOME", XKeycode.KEY_HOME); put("END", XKeycode.KEY_END)
        put("PAGEUP", XKeycode.KEY_PRIOR); put("PAGEDOWN", XKeycode.KEY_NEXT); put("DELETE", XKeycode.KEY_DEL)
        for (n in 6..12) runCatching { put("F$n", XKeycode.valueOf("KEY_F$n")) }
        put("[", XKeycode.KEY_BRACKET_LEFT); put("]", XKeycode.KEY_BRACKET_RIGHT); put("\\", XKeycode.KEY_BACKSLASH)
        put(";", XKeycode.KEY_SEMICOLON); put(",", XKeycode.KEY_COMMA); put(".", XKeycode.KEY_PERIOD)
        // [EXTRA]: beyond the add-on's own pool
        put("'", XKeycode.KEY_APOSTROPHE); put("`", XKeycode.KEY_GRAVE)
        put("G", XKeycode.KEY_G); put("J", XKeycode.KEY_J); put("Y", XKeycode.KEY_Y)
    }
    /** more keys the add-on may take here, after its own pool (it only takes one whose plain key and Ctrl chord do nothing in the
     *  game): one key of its pool cannot be pressed ([UNPRESSABLE]) and its free keys had only just been enough. Written into the
     *  installed add-on's Host.lua ([ThorAddon]) and told to the service ([extraKeys]) */
    val EXTRA = listOf("'", "`", "G", "J", "Y")
    @JvmStatic fun extraKeys(): Array<String> = EXTRA.toTypedArray()
    /** the keys of the add-on's POOL that cannot be pressed here: written into the installed add-on's Host.lua ([ThorAddon]) */
    val UNPRESSABLE = listOf("NUMPADDECIMAL")

    private const val HOLD_MS = 12L

    private fun <T> onKeys(wait: Long, f: () -> T): T? =
        try { keys.submit(Callable { f() }).get(wait, TimeUnit.SECONDS) } catch (t: Throwable) { Log.w(TAG, "keys: $t"); null }

    /** Ctrl (+ Alt, + Shift) + [key], pressed and let go */
    @JvmStatic fun chord(key: String, alt: Boolean, shift: Boolean): Boolean {
        val k = KEY[key] ?: return false
        return onKeys(5) {
            val x = xs ?: return@onKeys false
            val mods = buildList { add(XKeycode.KEY_CTRL_L); if (alt) add(XKeycode.KEY_ALT_L); if (shift) add(XKeycode.KEY_SHIFT_L) }
            try {
                for (m in mods) x.injectKeyPress(m)
                Thread.sleep(HOLD_MS)
                x.injectKeyPress(k)
                Thread.sleep(HOLD_MS)
                x.injectKeyRelease(k)
                Thread.sleep(HOLD_MS)
            } finally {
                for (m in mods.asReversed()) x.injectKeyRelease(m)        // never a modifier left held
            }
            Thread.sleep(HOLD_MS)
            true
        } ?: false
    }

    @JvmStatic fun enter(): Boolean = onKeys(5) {
        val x = xs ?: return@onKeys false
        x.injectKeyPress(XKeycode.KEY_ENTER); Thread.sleep(35); x.injectKeyRelease(XKeycode.KEY_ENTER); Thread.sleep(25)
        true
    } ?: false

    /** a chat line typed into the game's own chat box, character by character (the launcher's keyboard route: any language) */
    @JvmStatic fun text(s: String): Boolean = onKeys(60) {
        val t = typer ?: return@onKeys false
        if (xs == null) return@onKeys false
        t.typeTextNow(s)
        true
    } ?: false

    /** the add-on's heartbeat: the game is in the world. The launcher's own bookkeeping, which DS Forever's add-ons fed before: the
     *  saved sign-in's file goes once the world is reached, and the game's life is noted.
     *  NOT the world while a sign-in file waits unread and the game's traffic has stopped, or the run has not been in the world yet
     *  (2026-12-16 00:45, Wi-Fi down: the add-on spoke on for the half minute the game took to notice, each word deleted the
     *  re-login file written 5 s before, and the login screen came up with none; and at each Play an old word said "in the world"
     *  a second after the start) */
    @JvmStatic fun alive() {
        val now = System.currentTimeMillis()
        aliveAt = now
        main.post { show(true) }
        if (now - hooksAt < 5_000) return
        hooksAt = now
        main.post {
            runCatching {
                val login = com.jrees.wowcompanion.NativeLogin
                val waiting = login.active && !login.consumed && (login.trafficQuiet || !login.inWorldThisRun)
                if (com.jrees.wowcompanion.LauncherHooks.pkg != null && !waiting) { login.worldSeen(); login.keep() }
            }
            runCatching { com.jrees.wowcompanion.GameLife.inWorld() }
        }
    }

    // ------------------------------------------------------------------ the page (a view for the bottom window; main thread)

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun page(ctx: Context): View = WebView(ctx).apply {
        setBackgroundColor(Color.parseColor("#0d0b09"))
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = true
        isFocusable = true; isFocusableInTouchMode = true
        val web = this
        addJavascriptInterface(object {
            /** the page's Close (and its own "the game is gone" close): here the page stays, the game's end takes it down */
            @JavascriptInterface fun close() {}
            /** wireless debugging on (again), its address told to the PC; the address found so far ("" = none yet) */
            @JavascriptInterface fun debug(): String { ThorDebug.on(ctx); return ThorDebug.address() }
            @JavascriptInterface fun debugAddress(): String = ThorDebug.address()
            /** the page's Quit (asked twice there): the game closed the launcher's own way, then the app ([gameDown]) */
            @JavascriptInterface fun quit() {
                main.post {
                    Log.i(TAG, "quit asked on the page")
                    closeAfter = true
                    val q = quitGame
                    if (q != null) runCatching { q() }.onFailure { Log.w(TAG, "quit: ${it.message}"); closeApp() } else closeApp()
                    // a game that does not go (its own exit refused, the old close stuck): the app's windows go anyway
                    main.postDelayed({
                        if (closeAfter) { closeApp(); main.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 800) }
                    }, 25_000)
                }
            }
            @JavascriptInterface fun typing(on: Boolean) {
                main.post {
                    typingNow = on
                    if (!on) main.postDelayed({ gameAct?.get()?.let { a -> if (!topNow) takeTop(a, "the page stopped typing") } }, 400)
                    runCatching { DsForeverScreen.current?.thorTyping(on) }
                    val imm = ctx.getSystemService(InputMethodManager::class.java)
                    if (on) main.postDelayed({ web.requestFocus(); imm?.showSoftInput(web, InputMethodManager.SHOW_IMPLICIT) }, 250)
                    else imm?.hideSoftInputFromWindow(web.windowToken, 0)
                }
            }
        }, "Thor")
        webViewClient = object : WebViewClient() {
            override fun onReceivedError(view: WebView, req: WebResourceRequest, err: WebResourceError) {
                if (!req.isForMainFrame) return
                // the service is still starting (Python's first start takes a moment): the page asks again
                val html = """<html><body style="background:#0d0b09;color:#cfc6b4;font:16px sans-serif;display:flex;align-items:center;
                    justify-content:center;height:100vh;margin:0"><div>Thor Screen is starting&hellip;</div>
                    <script>setTimeout(function(){ location.href = "$URL" }, 1500)</script></body></html>"""
                view.loadDataWithBaseURL(URL, html, "text/html", "utf-8", null)
            }
        }
        visibility = if (System.currentTimeMillis() - aliveAt <= QUIET_MS) View.VISIBLE else View.GONE
        pageView = java.lang.ref.WeakReference(this)
        if (visibility == View.VISIBLE) main.post { under(this, shown = false); com.jrees.wowcompanion.SetupBridge.holdOff = true }
        loadUrl(URL)
    }
}
