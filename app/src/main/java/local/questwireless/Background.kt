package local.questwireless

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.concurrent.thread

/** Everything that happens without the panel: after a restart, and when the headset joins a Wi-Fi. */
object Background {
  private const val NOW = 1
  private const val DAILY = 2
  const val ANSWERED = 3
  private const val DAY = 24 * 60 * 60 * 1000L

  private fun wifi() = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()

  private fun onWifi(context: Context) =
      PendingIntent.getBroadcast(
          context,
          0,
          Intent(context, WifiReceiver::class.java),
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE, // Android adds which network it is.
      )

  /** Starts or stops everything, to match the switch. Safe to call again at any time. */
  fun update(context: Context) {
    val jobs = context.getSystemService(JobScheduler::class.java)
    val network = context.getSystemService(ConnectivityManager::class.java)
    network.unregisterNetworkCallback(onWifi(context))
    if (!Store(context).afterRestart) {
      jobs.cancelAll()
      return
    }
    network.registerNetworkCallback(wifi(), onWifi(context))
    if (jobs.getPendingJob(DAILY) == null) {
      // Android forgets an approved key after a week without use, so use it daily.
      jobs.schedule(
          JobInfo.Builder(DAILY, ComponentName(context, WifiJob::class.java))
              .setRequiredNetwork(wifi())
              .setPersisted(true)
              .setPeriodic(DAY)
              .build())
    }
  }

  /** Goes on after the person's answer. */
  fun answered(context: Context): Result =
      ThisHeadset.switch(context) { onAnswer() ?: Result.WifiNotApproved }
          .also { if (it != Result.WifiNotApproved) Store(context).lastResult = it.name }

  /** Runs once there is Wi-Fi, which may be a while after a restart. */
  fun runSoon(context: Context) {
    if (!Store(context).run { afterRestart && !paused }) return
    val job =
        JobInfo.Builder(NOW, ComponentName(context, WifiJob::class.java))
            .setRequiredNetwork(wifi())
            .setExpedited(true)
            .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .build()
    context.getSystemService(JobScheduler::class.java).schedule(job)
  }

  /**
   * Runs when Android's wireless debugging is switched on, which is what allowing the Wi-Fi does. Android may take
   * minutes to start this; [AnswerService] is quicker, and this is for when that isn't running.
   */
  fun runWhenAnswered(context: Context) {
    val setting = JobInfo.TriggerContentUri(Settings.Global.getUriFor(ThisHeadset.WIRELESS), 0)
    val job =
        JobInfo.Builder(ANSWERED, ComponentName(context, WifiJob::class.java))
            .addTriggerContentUri(setting)
            .setTriggerContentUpdateDelay(0)
            .setTriggerContentMaxDelay(1000)
            .build()
    context.getSystemService(JobScheduler::class.java).schedule(job)
  }
}

/** Which restart this is, counted by Android. */
private fun restart(context: Context) = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

class BootReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
    Log.i(ThisHeadset.TAG, "Started by ${intent.action}")
    if (intent.action == Intent.ACTION_BOOT_COMPLETED) Store(context).paused = false
    Background.update(context)
    Background.runSoon(context)
    if (intent.action == Intent.ACTION_BOOT_COMPLETED && Store(context).afterRestart) {
      context.startForegroundService(Intent(context, AnswerService::class.java))
    }
  }
}

class WifiReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    Log.i(ThisHeadset.TAG, "Joined a Wi-Fi")
    Background.runSoon(context)
  }
}

class WifiJob : JobService() {
  override fun onStartJob(job: JobParameters): Boolean {
    if (Store(this).paused) return false
    thread(name = "wifi-job") {
      if (job.jobId == Background.ANSWERED) {
        if (!ThisHeadset(this).wirelessDebugging) {
          jobFinished(job, false)
          Background.runWhenAnswered(this) // Something else changed it; keep waiting.
          return@thread
        }
        val result = Background.answered(this)
        jobFinished(job, false)
        if (result != Result.On) Background.runSoon(this)
        return@thread
      }
      // The question comes up by itself once after a restart. Asking again on every Wi-Fi would only be a nuisance.
      val restart = restart(this)
      val result = ThisHeadset.switch(this) { onWifi(mayAsk = Store(this@WifiJob).askedAfter != restart) }
      if (result == Result.WifiNotApproved) {
        Store(this).askedAfter = restart
        Background.runWhenAnswered(this)
      } else if (result == Result.On) {
        stopService(Intent(this, AnswerService::class.java)) // Nothing left to wait for.
      }
      Store(this).lastResult = result.name
      // Only problems that may pass by themselves are worth another try, and not for ever.
      val again = result in setOf(Result.NoWifi, Result.NotFound, Result.Failed)
      jobFinished(job, again && ++failures < MAX_FAILURES)
      if (!again) failures = 0
    }
    return true
  }

  override fun onStopJob(job: JobParameters) = true

  private companion object {
    const val MAX_FAILURES = 6
    @Volatile var failures = 0
  }
}

/**
 * Started with the headset, and gone again once the port is open. It does nothing but wait for Android's wireless
 * debugging to be switched on, which happens when the person allows the Wi-Fi.
 */
class AnswerService : Service() {
  private val worker = Executors.newSingleThreadExecutor()

  private val observer =
      object : ContentObserver(null) {
        override fun onChange(self: Boolean) = look()
      }

  override fun onCreate() {
    super.onCreate()
    val channel = NotificationChannel("waiting", "Waiting for Wi-Fi approval", NotificationManager.IMPORTANCE_MIN)
    getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    val notification =
        Notification.Builder(this, channel.id)
            .setSmallIcon(R.drawable.icon)
            .setContentTitle("Turning wireless debugging on")
            .setContentText("If Android asks about this network, choose Allow.")
            .build()
    startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    contentResolver.registerContentObserver(Settings.Global.getUriFor(ThisHeadset.WIRELESS), false, observer)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, id: Int) = START_NOT_STICKY

  private fun look() {
    try {
      worker.execute {
        // The app's own changes end up here too. By the time switch() is free again, those have been undone.
        if (Store(this).paused || !ThisHeadset(this).wirelessDebugging) return@execute
        if (Background.answered(this) == Result.On) stopSelf()
      }
    } catch (_: RejectedExecutionException) {} // Already stopping.
  }

  override fun onDestroy() {
    contentResolver.unregisterContentObserver(observer)
    worker.shutdown()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null
}
