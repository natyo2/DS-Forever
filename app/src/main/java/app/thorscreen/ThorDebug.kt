package app.thorscreen

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.provider.Settings
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * WIRELESS DEBUGGING WITHOUT THE SETTINGS PAGES (the user, 2026-12-15: "I just want to be able to quickly turn it on ... and for it to
 * tell me the IP address and port"). Android switches wireless debugging off at every Wi-Fi change and picks a new port each time, so:
 *  - [on] (each app start, and the page's button): switches it on, finds the port, and tells the PC's ThorScreen service (its
 *    /thoradb; the PC's tools then connect by themselves). The PC's addresses are lines of [PC_FILE], put there from the PC.
 *  - [address] is "ip:port" for the page to show.
 * Needs WRITE_SECURE_SETTINGS, which only adb can grant (pm grant app.thorscreen.forever android.permission.WRITE_SECURE_SETTINGS);
 * without it nothing is switched and the port of a debugging session switched on by hand is still found and told. Only a computer
 * whose key the Thor already trusts can connect.
 */
object ThorDebug {
    private const val TAG = "ThorScreen"
    /** one "host:port" of the PC's ThorScreen service per line */
    val PC_FILE = File(ThorHost.DEV, "pc.txt")
    @Volatile private var busy = false
    @Volatile private var last = ""

    /** the last address found ("ip:port"), "" = none yet */
    @JvmStatic fun address(): String = last

    @Volatile private var appCtx: Context? = null
    @Volatile private var keeper = false

    /** called now and then: Android switched wireless debugging off (a Wi-Fi change) -> on again, told again. Never while the game
     *  is up: on an access point not yet allowed, switching it on raises Android's "Allow wireless debugging on this network?",
     *  which takes the game off the screen (the user, 2026-12-21; the allowance is per access point, so each roam asked again).
     *  The page's Debug button still switches it on during play. */
    fun keep() {
        val app = appCtx ?: return
        if (ThorHost.up()) return
        val off = runCatching { Settings.Global.getInt(app.contentResolver, "adb_wifi_enabled", 0) == 0 }.getOrDefault(false)
        // not while adb already listens on its fixed port (the PC's `adb tcpip 5555`, there until a reboot): switching wireless
        // debugging on restarts adbd, which cut the PC's transfers on that port at every Wi-Fi roam (seen 2026-12-15)
        if (off && !fixedPortUp()) on(app)
    }

    private fun fixedPortUp(): Boolean = runCatching {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", 5555), 400); true }
    }.getOrDefault(false)

    @JvmStatic fun on(ctx: Context) {
        if (busy) return
        busy = true
        val app = ctx.applicationContext
        appCtx = app
        if (!keeper) {                                   // for as long as the app lives, game up or not: off -> on again, told again
            keeper = true
            Thread({ while (true) { Thread.sleep(15_000); runCatching { keep() } } }, "thorscreen-debug-keep").apply { isDaemon = true }.start()
        }
        Thread({
            try {
                runCatching {
                    if (Settings.Global.getInt(app.contentResolver, "adb_wifi_enabled", 0) == 0) {
                        Settings.Global.putInt(app.contentResolver, "adb_wifi_enabled", 1)
                        Log.i(TAG, "wireless debugging switched on")
                    }
                }.onFailure { Log.i(TAG, "wireless debugging left alone: ${it.message}") }
                var port = 0
                for (i in 0 until 6) {                       // adbd takes a moment to open its port
                    port = propPort().takeIf { it > 0 } ?: nsdPort(app)
                    if (port > 0) break
                    Thread.sleep(1500)
                }
                if (port <= 0) { Log.i(TAG, "wireless debugging: no port found"); return@Thread }
                val ips = ownIps()
                last = (ips.firstOrNull() ?: "?") + ":" + port
                Log.i(TAG, "wireless debugging at $last (all: $ips)")
                tellPc(port)
            } catch (t: Throwable) {
                Log.w(TAG, "wireless debugging: ${t.message}")
            } finally { busy = false }
        }, "thorscreen-debug").apply { isDaemon = true }.start()
    }

    /** adbd's own word for its port (a system property an app may not be allowed to read: 0 then) */
    private fun propPort(): Int = runCatching {
        val c = Class.forName("android.os.SystemProperties")
        (c.getMethod("get", String::class.java, String::class.java).invoke(null, "service.adb.tls.port", "") as String).toIntOrNull() ?: 0
    }.getOrDefault(0)

    /** the port as the Thor announces it on the network (the service whose address is one of ours) */
    private fun nsdPort(app: Context): Int {
        val nsd = app.getSystemService(NsdManager::class.java) ?: return 0
        val mine = ownIps().toSet()
        val done = CountDownLatch(1)
        var port = 0
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) { done.countDown() }
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onServiceLost(s: NsdServiceInfo) {}
            override fun onServiceFound(s: NsdServiceInfo) {
                runCatching {
                    @Suppress("DEPRECATION")
                    nsd.resolveService(s, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(s: NsdServiceInfo, e: Int) {}
                        override fun onServiceResolved(r: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            if (r.host?.hostAddress in mine) { port = r.port; done.countDown() }
                        }
                    })
                }
            }
        }
        return try {
            nsd.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
            done.await(4, TimeUnit.SECONDS)
            port
        } catch (t: Throwable) { 0 } finally { runCatching { nsd.stopServiceDiscovery(listener) } }
    }

    /** this device's IPv4 addresses, the Wi-Fi's first */
    private fun ownIps(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
            .flatMap { n -> n.inetAddresses.toList().filter { it.address.size == 4 }.mapNotNull { it.hostAddress } }
    }.getOrDefault(emptyList())

    private fun tellPc(port: Int) {
        val pcs = runCatching { PC_FILE.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") } }.getOrDefault(emptyList())
        for (pc in pcs) {
            val ok = runCatching {
                val c = URL("http://$pc/thoradb").openConnection() as HttpURLConnection
                c.connectTimeout = 4000; c.readTimeout = 4000
                c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write("{\"port\":$port}".toByteArray()) }
                c.responseCode == 200
            }.getOrDefault(false)
            Log.i(TAG, "wireless debugging: told $pc: $ok")
            if (ok) return
        }
    }
}
