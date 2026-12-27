package local.questwireless

import java.io.IOException

/** The Wi-Fi the user chose. The router's address is a first check; the name is asked of adb itself. */
data class HomeWifi(val name: String, val router: String)

enum class Result {
  On,
  Off,
  NoPermission,
  NoWifi,
  NoHome,
  OtherWifi,
  WifiNotApproved,
  KeyNotApproved,
  KeyAllowedOnce,
  WifiAllowedOnce,
  NotFound,
  Failed,
}

/** The connection to adb that [Switcher] needs. */
interface Adb : AutoCloseable {
  fun run(service: String): String
}

/** Everything [Switcher] needs from the headset, so its decisions can be tested without one. */
interface Headset {
  val hasPermission: Boolean
  /** The router's address on the Wi-Fi in use, or null without Wi-Fi. */
  val router: String?
  val home: HomeWifi?
  /** Android's own wireless debugging (the setting adb_wifi_enabled). */
  var wirelessDebugging: Boolean

  fun isOpen(port: Int): Boolean

  /** @throws KeyNotApproved if adb doesn't know this app's key. */
  fun connect(port: Int): Adb

  /**
   * The port Android's wireless debugging uses at the moment, or null if it didn't appear in time. With [someoneThere]
   * it also waits for the person in the headset to answer Android's question about a new Wi-Fi.
   */
  fun findWirelessPort(someoneThere: Boolean): Int?

  fun pause(millis: Long)
}

/**
 * Turns adb over Wi-Fi on at its usual port, and off again.
 *
 * Android's wireless debugging may be switched on by an app with the right permission, but picks a new port each time.
 * So it is used only as a way in: this connects to it from inside the headset, asks adb to listen on 5555, and
 * switches it off again.
 */
class Switcher(private val headset: Headset, private val log: (String) -> Unit = {}) {

  fun turnOn(someoneThere: Boolean = false): Result {
    if (!headset.hasPermission) return Result.NoPermission
    val home = headset.home ?: return Result.NoHome
    val router = headset.router ?: return Result.NoWifi
    if (router != home.router) return Result.OtherWifi

    if (headset.isOpen(PORT)) {
      // Connecting also keeps Android from forgetting this app's key, which it does after a week without use.
      return try {
        headset.connect(PORT).use { elsewhere(it, home) ?: Result.On }
      } catch (e: KeyNotApproved) {
        Result.KeyNotApproved
      } catch (e: IOException) {
        log("Port $PORT is open but didn't answer: ${e.javaClass.simpleName}")
        Result.Failed
      }
    }

    return throughWireless(home, someoneThere) {
      try {
        it.run("tcpip:$PORT")
      } catch (e: IOException) {
        log("adb closed the connection while changing port") // It restarts, so this is usual.
      }
      repeat(20) {
        headset.pause(500)
        if (headset.isOpen(PORT)) return@throughWireless confirm()
      }
      Result.Failed
    }
  }

  /**
   * Goes the way a restart would, but leaves the port alone, so that setting up can't cost the PC its connection. The
   * first round lets Android ask about the Wi-Fi; the second makes sure the answer was "always".
   */
  fun rehearse(): Result {
    if (!headset.hasPermission) return Result.NoPermission
    val home = headset.home ?: return Result.NoHome
    val first = throughWireless(home, someoneThere = true) { Result.On }
    if (first != Result.On) return first
    headset.pause(1500)
    val second = throughWireless(home, someoneThere = false) { Result.On }
    return if (second == Result.WifiNotApproved) Result.WifiAllowedOnce else second
  }

  /** Connects through Android's own wireless debugging, does [what], and leaves that setting as it was. */
  private fun throughWireless(home: HomeWifi, someoneThere: Boolean, what: (Adb) -> Result): Result {
    val wasOn = headset.wirelessDebugging
    try {
      if (!wasOn) headset.wirelessDebugging = true
      val port = headset.findWirelessPort(someoneThere)
      if (port == null) {
        // Android switches it straight back off on Wi-Fi that hasn't been approved for debugging.
        return if (!headset.wirelessDebugging) Result.WifiNotApproved else Result.NotFound
      }
      log("Wireless debugging is on")
      return headset.connect(port).use { elsewhere(it, home) ?: what(it) }
    } catch (e: KeyNotApproved) {
      return Result.KeyNotApproved
    } catch (e: IOException) {
      log("Couldn't talk to adb: ${e.javaClass.simpleName}")
      return Result.Failed
    } finally {
      if (!wasOn && headset.wirelessDebugging) headset.wirelessDebugging = false
    }
  }

  /** Null at home. Not being told the Wi-Fi's name is a failure, not a reason to act as if away. */
  private fun elsewhere(adb: Adb, home: HomeWifi): Result? =
      when (wifiName(adb)) {
        home.name -> null
        null -> Result.Failed
        else -> Result.OtherWifi
      }

  /** Port 5555 is open; make sure it is adb that answers there. */
  private fun confirm(): Result =
      try {
        headset.connect(PORT).close()
        Result.On
      } catch (e: KeyNotApproved) {
        Result.KeyNotApproved
      } catch (e: IOException) {
        Result.Failed
      }

  /** Closes port 5555. A USB cable still works afterwards. */
  fun turnOff(): Result {
    if (!headset.isOpen(PORT)) return Result.Off
    try {
      headset.connect(PORT).use {
        try {
          it.run("usb:")
        } catch (e: IOException) {
          log("adb closed the connection while closing the port")
        }
      }
    } catch (e: KeyNotApproved) {
      return Result.KeyNotApproved
    } catch (e: IOException) {
      return Result.Failed
    }
    repeat(20) {
      headset.pause(500)
      if (!headset.isOpen(PORT)) return Result.Off
    }
    return Result.Failed
  }

  /**
   * What to do when the headset starts or joins a Wi-Fi: open the port at home, and close it anywhere else. Without
   * [mayAsk], nothing is done that could make Android ask about the Wi-Fi again.
   */
  fun onWifi(mayAsk: Boolean = true): Result {
    if (!mayAsk && !headset.wirelessDebugging && !headset.isOpen(PORT)) return Result.WifiNotApproved
    val result = turnOn()
    if (result == Result.OtherWifi && headset.isOpen(PORT)) {
      log("Not the chosen Wi-Fi, so closing the port")
      return if (turnOff() == Result.Off) Result.OtherWifi else Result.Failed
    }
    return result
  }

  /**
   * The person in the headset has answered Android's question about the Wi-Fi. Allowing it switched wireless debugging
   * on, which isn't needed any more once the port is open. Null if it is still off.
   */
  fun onAnswer(): Result? {
    if (!headset.wirelessDebugging) return null
    val result = onWifi()
    if (result == Result.On) headset.wirelessDebugging = false
    return result
  }

  companion object {
    const val PORT = 5555

    fun wifiName(adb: Adb): String? = parseWifiName(adb.run("shell:cmd wifi status"))

    /** Finds the name in the line `Wifi is connected to "name"`. */
    internal fun parseWifiName(status: String): String? =
        status
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith(CONNECTED) && it.endsWith("\"") && it.length > CONNECTED.length + 1 }
            ?.substring(CONNECTED.length)
            ?.dropLast(1)

    private const val CONNECTED = "Wifi is connected to \""
  }
}
