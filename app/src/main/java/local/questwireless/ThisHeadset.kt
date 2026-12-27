package local.questwireless

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The real headset. Use it away from the main thread: nearly everything here waits for something. */
class ThisHeadset(context: Context) : Headset {
  private val app = context.applicationContext
  private val store = Store(app)

  override val hasPermission: Boolean
    get() =
        app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

  private fun wifi(): LinkProperties? {
    val manager = app.getSystemService(ConnectivityManager::class.java)
    @Suppress("DEPRECATION") // Lists every network; the active one could be a VPN.
    return manager.allNetworks
        .firstOrNull {
          val can = manager.getNetworkCapabilities(it)
          can?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
              !can.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        ?.let(manager::getLinkProperties)
  }

  override val router: String?
    get() =
        wifi()?.routes?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress

  val address: String?
    get() = wifi()?.linkAddresses?.firstOrNull { it.address is Inet4Address }?.address?.hostAddress

  override val home: HomeWifi?
    get() = store.home

  override var wirelessDebugging: Boolean
    get() = Settings.Global.getInt(app.contentResolver, WIRELESS, 0) == 1
    set(on) {
      Settings.Global.putInt(app.contentResolver, WIRELESS, if (on) 1 else 0)
    }

  override fun isOpen(port: Int) = AdbClient.isOpen(port)

  override fun connect(port: Int): Adb = Connection(AdbClient.connect(port, key(app)))

  override fun pause(millis: Long) = SystemClock.sleep(millis)

  /**
   * Android announces the port on the network under a known name. Other devices do too, so only an announcement from
   * one of this headset's own addresses counts.
   */
  override fun findWirelessPort(someoneThere: Boolean): Int? {
    val nsd = app.getSystemService(NsdManager::class.java)
    val waiting = ConcurrentLinkedQueue<NsdServiceInfo>()
    // Ours, but with a port that is closed: Android remembers the one from last time for a while. Asked again below.
    val outdated = ConcurrentLinkedQueue<NsdServiceInfo>()
    val busy = AtomicBoolean(false)
    val done = CountDownLatch(1)
    var port: Int? = null

    fun resolveNext() {
      if (done.count == 0L || !busy.compareAndSet(false, true)) return
      val service = waiting.poll()
      if (service == null) {
        busy.set(false)
        return
      }
      @Suppress("DEPRECATION") // Its replacement needs a newer Android than this app supports.
      nsd.resolveService(
          service,
          object : NsdManager.ResolveListener {
            override fun onServiceResolved(info: NsdServiceInfo) {
              if (isOwn(info.host)) {
                if (AdbClient.isOpen(info.port)) {
                  port = info.port
                  done.countDown()
                } else {
                  outdated.add(service)
                }
              }
              busy.set(false)
              resolveNext()
            }

            override fun onResolveFailed(info: NsdServiceInfo, error: Int) {
              busy.set(false)
              resolveNext()
            }
          })
    }

    val listener =
        object : NsdManager.DiscoveryListener {
          override fun onServiceFound(info: NsdServiceInfo) {
            waiting.add(info)
            resolveNext()
          }

          override fun onServiceLost(info: NsdServiceInfo) {}

          override fun onDiscoveryStarted(type: String) {}

          override fun onDiscoveryStopped(type: String) {}

          override fun onStartDiscoveryFailed(type: String, error: Int) = done.countDown()

          override fun onStopDiscoveryFailed(type: String, error: Int) {}
        }
    nsd.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
    try {
      val end = SystemClock.elapsedRealtime() + if (someoneThere) ANSWER_MILLIS else FIND_MILLIS
      while (SystemClock.elapsedRealtime() < end) {
        if (done.await(1, TimeUnit.SECONDS)) break
        if (!someoneThere && !wirelessDebugging) break // Android refused this Wi-Fi.
        while (true) waiting.add(outdated.poll() ?: break)
        resolveNext()
      }
    } finally {
      try {
        nsd.stopServiceDiscovery(listener)
      } catch (_: IllegalArgumentException) {} // It never started.
    }
    return port
  }

  private fun isOwn(host: InetAddress?) =
      host != null && (host.isLoopbackAddress || NetworkInterface.getByInetAddress(host) != null)

  /**
   * Remembers the Wi-Fi in use as home. Needs port 5555 open, so this is also when Android asks the person in the
   * headset to approve this app's key.
   */
  fun chooseHome(onAsking: () -> Unit): Result {
    val router = router ?: return Result.NoWifi
    if (!isOpen(Switcher.PORT)) return Result.Off
    return try {
      Connection(AdbClient.connect(Switcher.PORT, key(app), ASK_MILLIS, onAsking)).use {
        val name = Switcher.wifiName(it) ?: return Result.Failed
        store.home = HomeWifi(name, router)
      }
      // Without "Always allow" Android has forgotten the key already, and nothing would work after a restart.
      try {
        connect(Switcher.PORT).close()
        Result.On
      } catch (e: KeyNotApproved) {
        store.home = null
        Result.KeyAllowedOnce
      }
    } catch (e: java.io.IOException) {
      Result.KeyNotApproved // No, or no answer.
    }
  }

  private class Connection(private val client: AdbClient) : Adb {
    override fun run(service: String) = client.run(service)

    override fun close() = client.close()
  }

  companion object {
    const val WIRELESS = "adb_wifi_enabled"
    private const val FIND_MILLIS = 25_000L
    private const val ANSWER_MILLIS = 60_000L
    private const val ASK_MILLIS = 120_000
    const val TAG = "QuestWireless"
    private var loaded: AdbKey? = null

    @Synchronized
    fun key(context: Context): AdbKey =
        loaded ?: AdbKey.load(File(context.noBackupFilesDir, "adbkey")).also { loaded = it }

    /** One thing at a time: the panel and the background job could otherwise pull in different directions. */
    @Synchronized
    fun switch(context: Context, what: Switcher.() -> Result): Result =
        try {
          Switcher(ThisHeadset(context)) { Log.i(TAG, it) }.what()
        } catch (e: Exception) {
          Log.w(TAG, "Unexpected problem", e)
          Result.Failed
        }.also { Log.i(TAG, "Result: $it") }
  }
}

/** What the user chose, kept in the app's private storage. */
class Store(context: Context) {
  private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

  var home: HomeWifi?
    get() {
      return HomeWifi(prefs.getString("wifi", null) ?: return null, prefs.getString("router", null) ?: return null)
    }
    set(value) {
      prefs.edit().putString("wifi", value?.name).putString("router", value?.router).commit()
    }

  var afterRestart: Boolean
    get() = prefs.getBoolean("afterRestart", false)
    set(value) {
      prefs.edit().putBoolean("afterRestart", value).commit()
    }

  /** The way a restart goes has worked on the chosen Wi-Fi. */
  var rehearsed: Boolean
    get() = prefs.getBoolean("rehearsed", false)
    set(value) {
      prefs.edit().putBoolean("rehearsed", value).commit()
    }

  /** The restart after which Android was last asked about the Wi-Fi. */
  var askedAfter: Int
    get() = prefs.getInt("askedAfter", -1)
    set(value) {
      prefs.edit().putInt("askedAfter", value).commit()
    }

  /** The user pressed Turn off, which holds until the next restart or Turn on. */
  var paused: Boolean
    get() = prefs.getBoolean("paused", false)
    set(value) {
      prefs.edit().putBoolean("paused", value).commit()
    }

  /** How the last try without the user went, for the panel. */
  var lastResult: String?
    get() = prefs.getString("lastResult", null)
    set(value) {
      prefs.edit().putString("lastResult", value).putLong("lastTime", System.currentTimeMillis()).commit()
    }

  val lastTime: Long
    get() = prefs.getLong("lastTime", 0)
}
