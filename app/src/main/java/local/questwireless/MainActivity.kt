package local.questwireless

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.util.concurrent.Executors

/** The one panel: whether wireless debugging is on, where, and the few things to change about it. */
class MainActivity : Activity() {
  private val worker = Executors.newSingleThreadExecutor()
  private lateinit var store: Store
  private lateinit var state: TextView
  private lateinit var address: TextView
  private lateinit var message: TextView
  private lateinit var power: Button
  private lateinit var after: Switch
  private lateinit var last: TextView
  private lateinit var wifi: TextView
  private lateinit var choose: Button
  private lateinit var forget: Button
  private var busy = false
  private var problem: String? = null

  private class Status(val on: Boolean, val address: String?, val permission: Boolean)

  override fun onCreate(saved: Bundle?) {
    super.onCreate(saved)
    store = Store(this)
    val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(32), dp(28), dp(32), dp(28)) }

    state = page.text(30f, R.color.text, 0)
    address = page.text(22f, R.color.accent, 4).apply { setTextIsSelectable(true) }
    message = page.text(18f, R.color.warning, 12)
    power = page.button {
      store.paused = power.tag == true
      if (store.paused) act { turnOff() } else act { turnOn(someoneThere = true) }
    }

    after =
        Switch(this).apply {
          text = "Turn on after restart"
          textSize = 20f
          setTextColor(getColor(R.color.text))
          minHeight = dp(56)
          setOnCheckedChangeListener { _, on ->
            if (on != store.afterRestart) {
              store.afterRestart = on
              Background.update(this@MainActivity)
              if (!on) stopService(Intent(this@MainActivity, AnswerService::class.java))
            }
          }
        }
    page.addView(after, margins(24))
    page.text(16f, R.color.quiet, 0).text =
        "If Android asks about this network after a restart, choose Allow. The rest happens by itself."
    last = page.text(16f, R.color.quiet, 8)

    wifi = page.text(20f, R.color.text, 24)
    page.text(16f, R.color.quiet, 4).text =
        "While this is on, other devices on this Wi-Fi can ask to connect. A new computer still has to be allowed " +
            "in the headset."
    choose = page.button { chooseHome() }
    forget = page.button {
      store.home = null
      problem = null
      refresh()
    }
    forget.text = "Forget this Wi-Fi"
    setContentView(ScrollView(this).apply { addView(page) })
    show(null)
  }

  override fun onResume() {
    super.onResume()
    refresh()
  }

  override fun onDestroy() {
    worker.shutdown()
    super.onDestroy()
  }

  private fun act(what: Switcher.() -> Result) =
      work(
          "One moment… If Android asks about this network, tick “Always allow on this network” and choose Allow.") { ThisHeadset.switch(this, what) }

  private fun chooseHome() =
      work {
        store.rehearsed = false
        val chosen =
            ThisHeadset(this).chooseHome {
              say("Android is asking about a key. Tick “Always allow”, then choose Allow.")
            }
        if (chosen != Result.On) return@work chosen
        say("Trying it out… If Android asks about this network, tick “Always allow on this network”, then choose Allow.")
        ThisHeadset.switch(this) { rehearse() }.also { store.rehearsed = it == Result.On }
      }

  private fun say(text: String) = runOnUiThread { message.text = text }

  private fun work(waiting: String = "One moment…", what: () -> Result) {
    if (busy) return
    busy = true
    problem = null
    show(null)
    message.text = waiting
    message.visibility = View.VISIBLE
    worker.execute {
      val result = what()
      val status = status()
      runOnUiThread {
        busy = false
        problem = explain(result)
        show(status)
      }
    }
  }

  private fun refresh() {
    if (busy) return
    worker.execute {
      val status = status()
      runOnUiThread { if (!busy) show(status) }
    }
  }

  private fun status(): Status {
    val headset = ThisHeadset(this)
    return Status(headset.isOpen(Switcher.PORT), headset.address, headset.hasPermission)
  }

  private fun show(now: Status?) {
    // Turning it off is always possible; turning it on needs everything set up.
    power.isEnabled = now != null && (now.on || now.permission && now.address != null && store.home != null)
    choose.isEnabled = now != null && now.address != null
    forget.isEnabled = now != null
    after.isEnabled = now != null && now.permission && store.home != null && (store.rehearsed || store.afterRestart)
    after.isChecked = store.afterRestart
    val home = store.home
    wifi.text = if (home == null) "No Wi-Fi chosen yet" else "Only on this Wi-Fi: ${home.name}"
    choose.text =
        when {
          home == null -> "Use the Wi-Fi I’m on now"
          !store.rehearsed -> "Finish setting up"
          else -> "Change to the Wi-Fi I’m on now"
        }
    forget.visibility = if (home == null) View.GONE else View.VISIBLE
    last.text =
        store.lastResult?.let {
          val time = DateUtils.formatDateTime(this, store.lastTime, DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE)
          "Last checked by itself: $time. " + (explain(Result.valueOf(it)) ?: "It was on.")
        } ?: "It hasn’t run by itself yet."
    if (now == null) return

    val on = now.on
    state.text = if (on) "Wireless debugging is on" else "Wireless debugging is off"
    address.text = if (on) "${now.address}:${Switcher.PORT}" else ""
    address.visibility = if (on && now.address != null) View.VISIBLE else View.GONE
    power.text = if (on) "Turn off" else "Turn on"
    power.tag = on
    val note =
        when {
          now.address == null -> explain(Result.NoWifi)
          !now.permission -> explain(Result.NoPermission)
          problem != null -> problem
          home == null -> explain(Result.NoHome)
          !store.rehearsed -> "Setup isn’t finished: it hasn’t been tried on this Wi-Fi yet. Press the button below."
          else -> null
        }
    message.text = note
    message.visibility = if (note == null) View.GONE else View.VISIBLE
  }

  private fun explain(result: Result): String? =
      when (result) {
        Result.On -> null
        Result.Off -> if (store.home == null) "Turn it on once from a PC with a USB cable first." else null
        Result.NoPermission -> "This app needs its permission. Give it once from a PC, as the README describes."
        Result.NoWifi -> "Wi-Fi is off or not connected. Connect to your Wi-Fi first."
        Result.NoHome -> "Choose your home Wi-Fi below. This app does nothing on any other."
        Result.OtherWifi -> "This isn’t the Wi-Fi you chose, so it stays off."
        Result.WifiNotApproved ->
            "Android wants to know if this Wi-Fi may be used for debugging. Choose Allow if it is asking. If it isn’t, " +
                "press Turn on."
        Result.KeyNotApproved ->
            "Android doesn’t know this app’s key. Turn wireless debugging on from a PC, then choose your Wi-Fi again " +
                "below and allow the key."
        Result.KeyAllowedOnce ->
            "Android allowed this app only once, which isn’t enough after a restart. Press the button below again and " +
                "tick “Always allow” before choosing Allow."
        Result.WifiAllowedOnce ->
            "Android allowed this network only once, which isn’t enough after a restart. Press the button below again " +
                "and tick “Always allow on this network” before choosing Allow."
        Result.NotFound -> "Android’s wireless debugging didn’t start in time. Try again. If Android asks about this network, tick " +
                "“Always allow on this network” before choosing Allow."
        Result.Failed -> "That didn’t work. Try again."
      }

  private fun dp(size: Int) = (size * resources.displayMetrics.density).toInt()

  private fun margins(top: Int) =
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
          .apply { topMargin = dp(top) }

  private fun LinearLayout.text(size: Float, color: Int, top: Int) =
      TextView(context).also {
        it.textSize = size
        it.setTextColor(context.getColor(color))
        addView(it, margins(top))
      }

  private fun LinearLayout.button(onClick: () -> Unit) =
      Button(context).also {
        it.isAllCaps = false
        it.textSize = 20f
        it.minHeight = dp(56)
        it.setOnClickListener { onClick() }
        addView(it, margins(12))
      }
}
