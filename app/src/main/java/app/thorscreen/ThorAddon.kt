package app.thorscreen

import android.content.Context
import android.util.Log
import java.io.File

/**
 * THE GAME'S ADD-ONS FOR THOR SCREEN, set before every Play (the game stopped), after the launcher's own add-on setup:
 *  - the ThorScreen add-on from this APK (assets thorscreen/addon/ThorScreen) into <game>/<flavor>/Interface/AddOns/ThorScreen, with a
 *    Host.lua that names the keys this launcher cannot press;
 *  - DS Forever's own add-ons (WowCompanion*) moved OUT of Interface/AddOns into Interface/AddOns-off-ThorScreen: they bind the
 *    controller and the same key chords, and their bottom screen is not shown here. Nothing is deleted; the DS Forever app puts its
 *    own copies back by itself the next time IT starts the game from the same folder.
 */
object ThorAddon {
    private const val TAG = "ThorScreen"
    const val OFF_DIR = "AddOns-off-ThorScreen"

    fun install(ctx: Context, flavorRoot: File): String = try {
        val addons = File(flavorRoot, "Interface/AddOns").apply { mkdirs() }
        val moved = setAside(addons, File(flavorRoot, "Interface/$OFF_DIR"))
        val dest = File(addons, "ThorScreen")
        val fresh = File(addons, "ThorScreen.tsnew").apply { deleteRecursively() }
        val dev = File(ThorHost.DEV, "addon/ThorScreen")
        if (File(dev, "ThorScreen.toc").isFile) { dev.copyRecursively(fresh, overwrite = true); Log.i(TAG, "the add-on comes from $dev") }
        else ThorHost.copyAssets(ctx.applicationContext, "thorscreen/addon/ThorScreen", fresh)
        check(File(fresh, "ThorScreen.toc").isFile) { "the add-on is not in this build" }
        File(fresh, "Host.lua").writeText(hostLua(ThorHost.UNPRESSABLE, ThorHost.EXTRA))
        val old = File(addons, "ThorScreen.tsold").apply { deleteRecursively() }
        if (dest.exists()) check(dest.renameTo(old)) { "the installed add-on could not be replaced" }
        if (!fresh.renameTo(dest)) { old.renameTo(dest); error("the add-on could not be put in place") }
        old.deleteRecursively()
        "Thor Screen add-on installed" + (if (moved > 0) "; $moved DS Forever add-ons set aside" else "")
    } catch (t: Throwable) {
        Log.w(TAG, "add-on setup: ${t.message}", t)
        "Thor Screen add-on NOT installed: ${t.message}"
    }.also { Log.i(TAG, it) }

    /** DS Forever's add-on folders out of [addons] into [off] (an older copy there is replaced); how many moved */
    internal fun setAside(addons: File, off: File): Int {
        val ours = addons.listFiles { f -> f.isDirectory && f.name.startsWith("WowCompanion") }.orEmpty()
        if (ours.isEmpty()) return 0
        off.mkdirs()
        var n = 0
        for (d in ours) {
            val to = File(off, d.name)
            to.deleteRecursively()
            if (d.renameTo(to)) n++ else Log.w(TAG, "could not set aside ${d.name}")
        }
        return n
    }

    internal fun hostLua(skip: List<String>, extra: List<String>): String =
        "-- ThorScreen / Host.lua (written by the Thor Screen app at each Play): the keys of Keys.lua's POOL this launcher cannot press\n" +
            "TS_HOST_SKIP = { " + skip.joinToString(", ") { "[\"$it\"] = true" } + " }\n" +
            "-- the log is flushed (about 60 KB of padding each time) at most this often, in seconds: the game's log is on slow storage here\n" +
            "TS_HOST_FLUSH_GAP = 1.0\n" +
            "-- more keys this launcher can press, offered to Keys.lua after its own pool\n" +
            "TS_HOST_EXTRA = { " + extra.joinToString(", ") { "\"$it\"" } + " }\n"
}
