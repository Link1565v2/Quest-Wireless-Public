package local.questwireless

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SwitcherTest {
  /** A headset at home with everything set up, just restarted. */
  private class Fake : Headset {
    override var hasPermission = true
    override var router: String? = "192.0.2.1"
    override var home: HomeWifi? = HomeWifi("Home", "192.0.2.1")
    var wifi: String? = "Home"
    var open = false
    var keyKnown = true
    var wifiApproved = true
    var announced = true
    var approvals = Int.MAX_VALUE // How often the Wi-Fi is let through: once, without "always".
    var opensPort = true
    val asked = mutableListOf<String>()
    val switched = mutableListOf<Boolean>()

    override var wirelessDebugging = false
      set(on) {
        switched += on
        field = on && wifiApproved && approvals-- > 0
      }

    override fun isOpen(port: Int) = port == Switcher.PORT && open

    override fun findWirelessPort(someoneThere: Boolean) = if (wirelessDebugging && announced) 40_000 else null

    override fun pause(millis: Long) {}

    override fun connect(port: Int): Adb {
      if (!keyKnown) throw KeyNotApproved()
      assertTrue(isOpen(port) || port == 40_000 && wirelessDebugging)
      return object : Adb {
        override fun run(service: String): String {
          asked += service
          return when (service) {
            "tcpip:5555" -> throw IOException("adb restarted").also { open = opensPort }
            "usb:" -> "restarting in USB mode".also { open = false }
            else -> if (wifi == null) "Wifi is disabled" else "Wifi is enabled\nWifi is connected to \"$wifi\"\nWifiInfo: x"
          }
        }

        override fun close() {}
      }
    }
  }

  private val headset = Fake()
  private val switcher = Switcher(headset)

  @Test
  fun `after a restart at home the port opens and Android's own switch goes back off`() {
    assertEquals(Result.On, switcher.onWifi())
    assertTrue(headset.open)
    assertFalse(headset.wirelessDebugging)
    assertEquals(listOf(true, false), headset.switched)
  }

  @Test
  fun `wireless debugging the user had on stays on`() {
    headset.wirelessDebugging = true
    assertEquals(Result.On, switcher.turnOn())
    assertTrue(headset.wirelessDebugging)
  }

  @Test
  fun `nothing is touched when it is already on`() {
    headset.open = true
    assertEquals(Result.On, switcher.onWifi())
    assertTrue(headset.switched.isEmpty())
    assertEquals(listOf("shell:cmd wifi status"), headset.asked)
  }

  @Test
  fun `nothing is touched without permission, Wi-Fi or a chosen Wi-Fi`() {
    headset.hasPermission = false
    assertEquals(Result.NoPermission, switcher.onWifi())
    headset.hasPermission = true
    headset.router = null
    assertEquals(Result.NoWifi, switcher.onWifi())
    headset.home = null
    assertEquals(Result.NoHome, switcher.onWifi())
    assertTrue(headset.switched.isEmpty() && headset.asked.isEmpty())
  }

  @Test
  fun `another router means nothing is even switched on`() {
    headset.router = "198.51.100.1"
    assertEquals(Result.OtherWifi, switcher.onWifi())
    assertTrue(headset.switched.isEmpty() && headset.asked.isEmpty())
  }

  @Test
  fun `another Wi-Fi with the same router address never gets the port`() {
    headset.wifi = "Cafe"
    assertEquals(Result.OtherWifi, switcher.onWifi())
    assertFalse(headset.open)
    assertFalse(headset.wirelessDebugging)
    assertFalse("tcpip:5555" in headset.asked)
  }

  @Test
  fun `a port still open on another Wi-Fi is closed`() {
    for (router in listOf("192.0.2.1", "198.51.100.1")) {
      headset.open = true
      headset.wifi = "Cafe"
      headset.router = router
      assertEquals(Result.OtherWifi, switcher.onWifi())
      assertFalse(headset.open)
    }
  }

  @Test
  fun `an unknown Wi-Fi name is a failure and doesn't close the port`() {
    headset.open = true
    headset.wifi = null
    assertEquals(Result.Failed, switcher.onWifi())
    assertTrue(headset.open)
  }

  @Test
  fun `each problem is told apart and leaves Android's switch off`() {
    headset.wifiApproved = false
    assertEquals(Result.WifiNotApproved, switcher.turnOn())
    headset.wifiApproved = true
    headset.announced = false
    assertEquals(Result.NotFound, switcher.turnOn())
    headset.announced = true
    headset.keyKnown = false
    assertEquals(Result.KeyNotApproved, switcher.turnOn())
    headset.keyKnown = true
    headset.opensPort = false
    assertEquals(Result.Failed, switcher.turnOn())
    assertFalse(headset.wirelessDebugging)
  }

  @Test
  fun `rehearsing goes the whole way without touching the port`() {
    headset.open = true
    assertEquals(Result.On, switcher.rehearse())
    assertTrue(headset.open)
    assertEquals(listOf(true, false, true, false), headset.switched)
    assertTrue(headset.asked.all { it == "shell:cmd wifi status" })
  }

  @Test
  fun `rehearsing notices an approval that won't last`() {
    headset.approvals = 1
    assertEquals(Result.WifiAllowedOnce, switcher.rehearse())
    headset.approvals = 0
    assertEquals(Result.WifiNotApproved, switcher.rehearse())
    assertFalse(headset.wirelessDebugging)
  }

  @Test
  fun `a forgotten Wi-Fi is asked about once, and allowing it does the rest`() {
    headset.wifiApproved = false
    assertEquals(Result.WifiNotApproved, switcher.onWifi())
    assertNull(switcher.onAnswer())
    headset.switched.clear()
    assertEquals(Result.WifiNotApproved, switcher.onWifi(mayAsk = false))
    assertTrue(headset.switched.isEmpty())
    headset.wifiApproved = true
    headset.wirelessDebugging = true // Android does this when the person allows it.
    assertEquals(Result.On, switcher.onAnswer())
    assertTrue(headset.open)
    assertFalse(headset.wirelessDebugging)
  }

  @Test
  fun `not asking again still closes the port elsewhere`() {
    headset.open = true
    headset.wifi = "Cafe"
    assertEquals(Result.OtherWifi, switcher.onWifi(mayAsk = false))
    assertFalse(headset.open)
  }

  @Test
  fun `turning off closes the port`() {
    headset.open = true
    assertEquals(Result.Off, switcher.turnOff())
    assertFalse(headset.open)
  }

  @Test
  fun `odd Wi-Fi names are read whole`() {
    assertEquals("a \"b\" c", Switcher.parseWifiName("Wifi is connected to \"a \"b\" c\"\r\nWifiInfo: SSID: \"no\""))
    assertNull(Switcher.parseWifiName("Wifi is enabled\nWifi is not connected"))
    assertNull(Switcher.parseWifiName(""))
  }
}
