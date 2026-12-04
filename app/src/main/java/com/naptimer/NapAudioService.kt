package com.naptimer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.IOException

open class NapAudioService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var player: ExoPlayer
    private var generation = 0
    private var isRinging = false
    private var sessionId = ""
    private var activeSleepSessionId = ""
    private var activeSleepSoundRes = 0
    // 走兜底通知时锁归兜底路径所有，onDestroy 不能把它顺手放掉。
    private var fallbackActive = false
    /** 响铃期间手动持有的音频焦点，null 表示当前没在为闹铃持有焦点。 */
    private var alarmFocus: AudioFocusRequest? = null

    /**
     * 单独留一个可覆写的入口，便于单测模拟 Android 12+ 在 Service.startForeground()
     * 抛异常的路径（该方法在 framework 里是 final，无法直接 override）。
     */
    protected open fun beginForeground(id: Int, notification: Notification) {
        startForeground(id, notification)
    }

    override fun onCreate() {
        super.onCreate()
        createChannels(this)
        player = ExoPlayer.Builder(this).build()
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                handlePlaybackError()
            }
        })
    }

    internal fun handlePlaybackError() {
        fallbackActive = true
        activeSleepSessionId = ""
        activeSleepSoundRes = 0
        notifyFailure(this, sessionId, isRinging)
        stopSelf()
    }

    /**
     * Media3 只为 USAGE_MEDIA / USAGE_GAME 自动接管焦点，闹铃得自己申请，否则别的应用
     * 正在放的音乐、播客会跟闹铃混在一起。申请的是临时焦点：停止时放弃，对方可以自己恢复。
     */
    private fun acquireAlarmFocus() {
        if (alarmFocus != null) return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_ALARM)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            // 闹铃不因焦点变化而停或变小：它必须响到用户关闭为止。
            .setOnAudioFocusChangeListener { }
            .setWillPauseWhenDucked(false)
            .build()
        getSystemService(AudioManager::class.java).requestAudioFocus(request)
        alarmFocus = request
    }

    private fun releaseAlarmFocus() {
        alarmFocus?.let { getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) }
        alarmFocus = null
    }

    // START_REDELIVER_INTENT 让进程被杀后系统用原 intent 重建服务（响铃不至于无声死掉）。
    // 会话状态以 DataStore 为准，重投的 intent 仍会走下面的严格读校验；收尾一律用无参
    // stopSelf()，不受"旧 startId 已被新请求取代"影响，generation 保证只有最新请求会收尾。
    // isRinging / sessionId 描述的是"服务现在确认在为哪个会话做什么"，只在请求通过校验后
    // 才改写：它们决定 onDestroy 放不放亮屏锁，一个还没被证明有效的请求不能先把它们改掉。
    override fun onStartCommand(intent: Intent?, flags: Int, _startId: Int): Int {
        val id = intent?.getStringExtra(EXTRA_SESSION_ID) ?: run {
            stopSelf()
            return START_NOT_STICKY
        }
        val ringing = intent.getBooleanExtra(EXTRA_RINGING, false)
        val request = ++generation
        // full-screen intent 只在通知首次投递时触发。先撤掉上一次响铃留下的通知，
        // 保证下面这次 startForeground 是一次新的 post，而不是对旧通知的更新。
        if (ringing) cancelAlarmNotifications(this)
        val manager = getSystemService(NotificationManager::class.java)
        try {
            // 前台通知必须在这里就发：startForegroundService() 之后系统留给 startForeground()
            // 的时间很短，等不了下面的读盘校验。通知内容先按新请求发，校验后再按结果更正。
            beginForeground(
                if (ringing) ALARM_NOTIFICATION_ID else NOTIFICATION_ID,
                serviceNotification(this, id, ringing),
            )
        } catch (_: RuntimeException) {
            // Android 12+ 拒绝后台启动前台服务时，异常在 Service.startForeground() 抛出，
            // 而不是在 Context.startForegroundService()。所以兜底必须放在这里。
            // notifyFailure 会重新点亮屏幕，随后 stopSelf 触发的 onDestroy 绝不能再释放这把锁。
            fallbackActive = true
            notifyFailure(this, id, ringing)
            stopSelf()
            return START_NOT_STICKY
        }
        fallbackActive = false
        scope.launch {
            val state = try {
                NapStore(applicationContext).current()
            } catch (_: IOException) {
                // 读失败时无法判断这个请求是否有效。正在为同一会话响铃的服务保持原状，
                // 否则一个过期的助眠请求就能把闹铃带停；其余情况维持原有的兜底。
                if (request == generation && !(isRinging && sessionId == id)) {
                    if (ringing) {
                        // 读失败时会话大概率仍在 RINGING：静默自停会让锁屏上的闹钟
                        // 无声无通知地死掉。走与 ring() claimAlarm 失败相同的系统闹铃兜底，
                        // 锁归兜底所有，onDestroy 不得释放。
                        fallbackActive = true
                        notifyFailure(this@NapAudioService, id, ringing = true)
                    }
                    stopSelf()
                }
                return@launch
            }
            if (request != generation) return@launch
            // 助眠请求发出后才到点、被闹铃追上时，读到的同一会话已是 RINGING。磁盘是唯一事实：
            // 直接转成响铃，而不是当无效请求 stopSelf()——那会把紧随其后的响铃请求
            // 落在一个正在销毁的实例上，到点就没有声音。
            val ring = ringing || (state.id == id && state.status == NapStatus.RINGING)
            val expected = if (ring) NapStatus.RINGING else NapStatus.ACTIVE
            if (state.id != id || state.status != expected || (!ring && !state.sound)) {
                if (ringing) cancelAlarmNotifications(this@NapAudioService)
                stopSelf()
                return@launch
            }
            sessionId = id
            isRinging = ring
            val soundResource = if (ring) R.raw.alarm else SleepSound.fromId(state.soundId).resId
            if (ring) {
                activeSleepSessionId = ""
                activeSleepSoundRes = 0
                manager.cancel(NOTIFICATION_ID)
                // 被闹铃追上的助眠请求，入口处先按"正在午睡"发过前台通知，这里换成响铃的那份。
                if (!ringing) {
                    try {
                        beginForeground(
                            ALARM_NOTIFICATION_ID,
                            serviceNotification(this@NapAudioService, id, ringing = true),
                        )
                    } catch (_: RuntimeException) {
                        handlePlaybackError()
                        return@launch
                    }
                }
                // full-screen intent 必须由 NotificationManager.notify() 单独投递：挂在
                // startForeground() 上的通知走前台服务通道，系统不会为它拉起全屏 Activity，
                // 锁屏就只剩一条不亮屏的 heads-up。仅在状态校验通过后投递，避免竞态遗留。
                manager.notify(ALARM_ALERT_ID, alarmNotification(this@NapAudioService, id))
            } else if (
                activeSleepSessionId == id &&
                activeSleepSoundRes == soundResource &&
                player.playbackState != Player.STATE_IDLE &&
                player.playbackState != Player.STATE_ENDED &&
                player.playWhenReady
            ) {
                return@launch
            } else {
                activeSleepSessionId = id
                activeSleepSoundRes = soundResource
            }
            val attributes = AudioAttributes.Builder()
                .setUsage(if (ring) C.USAGE_ALARM else C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build()
            // Media3 只为 USAGE_MEDIA / USAGE_GAME 自动接管焦点，USAGE_ALARM 传 true 会直接抛异常；
            // 闹铃的焦点在播放开始后手动申请。
            player.setAudioAttributes(attributes, !ring)
            if (ring) player.stop()
            player.setMediaItem(MediaItem.fromUri(Uri.parse("android.resource://$packageName/$soundResource")))
            player.volume = 1f
            player.repeatMode = Player.REPEAT_MODE_ONE
            player.prepare()
            player.play()
            if (ring) acquireAlarmFocus()
        }
        return START_REDELIVER_INTENT
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        player.release()
        releaseAlarmFocus()
        // 服务被系统杀掉时声音也没了，别让屏幕继续亮着；正常关闭时 NapAlarm.stop 已先释放。
        // 但前台服务/播放失败走兜底通知时，锁是 notifyFailure() 刚申请的，屏幕刚亮就释放
        // 会让兜底自我抵消；这把锁由 NapAlarm.stop() 或锁自身超时来收尾。
        if (isRinging && !fallbackActive) NapScreenWake.release()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SESSION_ID = "id"
        const val EXTRA_RINGING = "ringing"

        private const val NOTIFICATION_ID = 1001
        private const val SESSION_NOTIFICATION_ID = 1003
        /** 前台服务自己的低调通知，不带 full-screen intent。 */
        private const val ALARM_NOTIFICATION_ID = 1004
        /** 独立投递、负责触发 full-screen intent 的响铃通知。 */
        internal const val ALARM_ALERT_ID = 1005
        private const val INFO_NOTIFICATION_ID = 1006
        private const val PLAYBACK_CHANNEL = "nap_playback"
        private const val ALARM_CHANNEL = "nap_alarm"
        private const val FALLBACK_CHANNEL = "nap_alarm_fallback"
        private const val INFO_CHANNEL = "nap_info"
        private const val REQUEST_OPEN = 1
        private const val REQUEST_FULL_SCREEN = 2
        private const val REQUEST_STOP = 3
        private const val PI_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        fun start(context: Context, id: String, ringing: Boolean) {
            val intent = Intent(context, NapAudioService::class.java)
                .putExtra(EXTRA_SESSION_ID, id)
                .putExtra(EXTRA_RINGING, ringing)
            ContextCompat.startForegroundService(context, intent)
        }

        /** API 34 起 USE_FULL_SCREEN_INTENT 需要用户授权；低版本随清单声明自动生效。 */
        fun canUseFullScreenIntent(context: Context): Boolean =
            Build.VERSION.SDK_INT < 34 ||
                context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()

        private fun createChannels(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(PLAYBACK_CHANNEL, "午睡音乐", NotificationManager.IMPORTANCE_LOW),
            )
            val alarm = NotificationChannel(ALARM_CHANNEL, "午睡闹钟", NotificationManager.IMPORTANCE_HIGH)
            alarm.setSound(null, null)
            manager.createNotificationChannel(alarm)
            manager.createNotificationChannel(
                NotificationChannel(INFO_CHANNEL, "午睡提醒", NotificationManager.IMPORTANCE_DEFAULT),
            )
            // 闹铃服务可能被系统拒绝在后台启动；用系统闹铃音兜底，避免整次午睡静默失败。
            val fallback = NotificationChannel(
                FALLBACK_CHANNEL,
                "午睡闹钟（备用提示）",
                NotificationManager.IMPORTANCE_HIGH,
            )
            fallback.setSound(
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) ?: Settings.System.DEFAULT_ALARM_ALERT_URI,
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_ALARM)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            manager.createNotificationChannel(fallback)
        }

        private fun openPendingIntent(context: Context, id: String, ringing: Boolean): PendingIntent {
            val target = if (ringing) NapRingingActivity::class.java else MainActivity::class.java
            val intent = Intent(context, target)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .setData(Uri.parse("naptimer://open/$id"))
                .putExtra(EXTRA_SESSION_ID, id)
            return PendingIntent.getActivity(context, REQUEST_OPEN, intent, PI_FLAGS)
        }

        /** 与 contentIntent 用不同的 requestCode 和 data，避免部分 SystemUI 上互相干扰。 */
        private fun fullScreenPendingIntent(context: Context, id: String): PendingIntent {
            val intent = Intent(context, NapRingingActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .setData(Uri.parse("naptimer://ringing/$id"))
                .putExtra(EXTRA_SESSION_ID, id)
            return PendingIntent.getActivity(context, REQUEST_FULL_SCREEN, intent, PI_FLAGS)
        }

        private fun stopPendingIntent(context: Context, id: String): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                REQUEST_STOP,
                Intent(context, NapStopReceiver::class.java)
                    .setData(Uri.parse("naptimer://stop/$id"))
                    .putExtra(EXTRA_SESSION_ID, id),
                PI_FLAGS,
            )

        /** 前台服务维持运行用的通知：低调、不带 FSI，也不参与 heads-up 竞争。 */
        private fun serviceNotification(
            context: Context,
            id: String,
            ringing: Boolean,
            text: String? = null,
        ): Notification =
            NotificationCompat.Builder(context, PLAYBACK_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle(if (ringing) "午睡闹钟正在响铃" else "正在午睡")
                .setContentText(text ?: if (ringing) "点开可关闭闹钟" else "助眠音乐正在播放")
                .setContentIntent(openPendingIntent(context, id, ringing))
                .setOngoing(true)
                .setCategory(if (ringing) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_TRANSPORT)
                .addAction(
                    R.drawable.ic_notification_stop,
                    if (ringing) "关闭闹钟" else "停止午睡",
                    stopPendingIntent(context, id),
                )
                .build()

        /**
         * 真正负责唤醒的响铃通知。必须由 NotificationManager.notify() 单独 post，
         * FSI 才会被系统当作一次新的高优先级投递去拉起全屏 Activity。
         */
        private fun alarmNotification(context: Context, id: String): Notification {
            val builder = NotificationCompat.Builder(context, ALARM_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("午睡结束")
                .setContentText("休息好了，慢慢醒来")
                .setContentIntent(openPendingIntent(context, id, ringing = true))
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .addAction(
                    R.drawable.ic_notification_stop,
                    "关闭闹钟",
                    stopPendingIntent(context, id),
                )
            // 没有全屏权限时系统只会给 60 秒 heads-up；不挂 FSI，靠 VISIBILITY_PUBLIC
            // + 真实图标的动作按钮 + NapScreenWake 亮屏保证锁屏仍有关闭入口。
            if (canUseFullScreenIntent(context)) {
                builder.setFullScreenIntent(fullScreenPendingIntent(context, id), true)
            }
            return builder.build()
        }

        fun notifySession(context: Context, id: String, text: String) {
            createChannels(context)
            context.getSystemService(NotificationManager::class.java).notify(
                id,
                SESSION_NOTIFICATION_ID,
                serviceNotification(context, id, ringing = false, text = text),
            )
        }

        fun cancelSessionNotification(context: Context, id: String) {
            context.getSystemService(NotificationManager::class.java).cancel(id, SESSION_NOTIFICATION_ID)
        }

        /** 撤掉上次响铃残留的通知，避免 full-screen intent 被当成「更新」而不再触发。 */
        fun cancelAlarmNotifications(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.cancel(ALARM_NOTIFICATION_ID)
            manager.cancel(ALARM_ALERT_ID)
        }

        /**
         * 服务起不来或播放出错时的告警：必须自带关闭入口，不能只留一条纯文字通知。
         * 响铃兜底是服务起不来时唯一的关闭入口，必须常驻、不能被顺手滑掉；助眠播放失败
         * 不影响已经排好的闹钟，只是一条普通提醒，不该占用闹钟的高优先级渠道。
         */
        fun notifyFailure(context: Context, id: String, ringing: Boolean = true) {
            createChannels(context)
            // 服务起不来时没有 Activity 会帮忙亮屏，兜底通知自己也要能点亮屏幕。
            if (ringing) NapScreenWake.acquire(context)
            val builder = NotificationCompat.Builder(context, if (ringing) FALLBACK_CHANNEL else INFO_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle(if (ringing) "午睡结束" else "助眠音乐无法播放")
                .setContentText(if (ringing) "闹铃无法播放，已改用系统闹铃声音提示" else "闹钟仍已设置，请打开应用查看")
                .setContentIntent(openPendingIntent(context, id, ringing))
                .setCategory(if (ringing) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_REMINDER)
                .setPriority(if (ringing) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(ringing)
                .addAction(
                    R.drawable.ic_notification_stop,
                    if (ringing) "关闭闹钟" else "停止午睡",
                    stopPendingIntent(context, id),
                )
            if (ringing && canUseFullScreenIntent(context)) {
                builder.setFullScreenIntent(fullScreenPendingIntent(context, id), true)
            }
            context.getSystemService(NotificationManager::class.java).notify(ALARM_ALERT_ID, builder.build())
        }

        /** 会话在没有响铃的情况下结束（例如重启期间已到点）或操作未能保存时，留一条安静的提示。 */
        fun notifyMissed(context: Context, text: String, title: String = "午睡已结束") {
            createChannels(context)
            val open = PendingIntent.getActivity(
                context,
                4,
                // 带上应用自己的回跳来源：MainActivity.onNewIntent 有白名单，
                // 这类"请重新打开应用"的提示必须能触发一次会话恢复校验。
                Intent(context, MainActivity::class.java)
                    .setData(Uri.parse("naptimer://open/missed")),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notice = NotificationCompat.Builder(context, INFO_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            context.getSystemService(NotificationManager::class.java).notify(INFO_NOTIFICATION_ID, notice)
        }
    }
}

class NapStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(NapAudioService.EXTRA_SESSION_ID) ?: return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                NapAlarm.stop(context, id)
            } finally {
                pending.finish()
            }
        }
    }
}
