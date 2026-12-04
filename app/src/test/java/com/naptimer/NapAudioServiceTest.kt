package com.naptimer

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34, 35], shadows = [TestNotificationManagerShadow::class])
class NapAudioServiceTest {
    @Before
    fun setUp() = resetNapTestState(RuntimeEnvironment.getApplication())

    @After
    fun tearDown() = resetNapTestState(RuntimeEnvironment.getApplication())

    private fun extractPlayer(service: NapAudioService): ExoPlayer {
        val field = NapAudioService::class.java.getDeclaredField("player")
        field.isAccessible = true
        return field.get(service) as ExoPlayer
    }

    private fun setServiceField(service: NapAudioService, name: String, value: Any?) {
        val field = NapAudioService::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(service, value)
    }

    /** 启动助眠播放并等到第一次重配逻辑全部执行完，再交出 player。 */
    private suspend fun startSleepAudio(context: Context, service: NapAudioService, id: String): ExoPlayer {
        service.onStartCommand(
            Intent(context, NapAudioService::class.java)
                .putExtra("id", id)
                .putExtra("ringing", false),
            0,
            1,
        )
        val player = extractPlayer(service)
        withTimeout(5_000) {
            while (player.mediaItemCount == 0 || !player.playWhenReady) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        return player
    }

    /**
     * 音频重配 guard 的反例驱动器：四个条件任一失效都必须真正重新配置播放器。
     *
     * 用 player.volume 当哨兵——重配分支会把它写回 1f，guard 短路（return@launch）
     * 则保持 0.25f。比观察播放位置更确定：不受 seekTo 在 IDLE 状态下是否生效影响。
     */
    private suspend fun assertGuardReconfigures(
        tag: String,
        breakGuard: (NapAudioService, ExoPlayer) -> Unit,
    ) {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare(tag, 20, true, "calm", 1_000, 1_000)
        assertTrue(store.activate(tag))
        val controller = Robolectric.buildService(NapAudioService::class.java).create()
        val service = controller.get()
        try {
            val player = startSleepAudio(context, service, tag)
            player.volume = 0.25f
            breakGuard(service, player)
            service.onStartCommand(
                Intent(context, NapAudioService::class.java)
                    .putExtra("id", tag)
                    .putExtra("ringing", false),
                0,
                2,
            )
            withTimeout(5_000) {
                while (player.volume != 1f) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun ringingUsesANewFullScreenNotificationAfterSleepAudio() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        TestNotificationManagerShadow.canUseFullScreenIntentResult = true
        val store = NapStore(context)
        store.prepare("transition", 20, true, "calm", 1_000, 1_000)
        assertTrue(store.activate("transition"))
        val controller = Robolectric.buildService(NapAudioService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(
                Intent(context, NapAudioService::class.java)
                    .putExtra("id", "transition")
                    .putExtra("ringing", false),
                0,
                1,
            )
            val sleepNotificationId = shadowOf(service).lastForegroundNotificationId
            val player = extractPlayer(service)
            withTimeout(5_000) {
                while (player.mediaItemCount == 0) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }

            assertTrue(store.claimAlarm("transition"))
            service.onStartCommand(
                Intent(context, NapAudioService::class.java)
                    .putExtra("id", "transition")
                    .putExtra("ringing", true),
                0,
                2,
            )
            assertTrue(sleepNotificationId != shadowOf(service).lastForegroundNotificationId)
            // 前台服务通知只负责维持服务，不能挂 FSI；全屏界面靠独立 notify 的响铃通知。
            assertNull(shadowOf(service).lastForegroundNotification.fullScreenIntent)
            val manager = context.getSystemService(NotificationManager::class.java)
            val alert = awaitAlarmAlert(manager)
            assertNotNull(alert.fullScreenIntent)
            assertEquals(Notification.VISIBILITY_PUBLIC, alert.visibility)

            withTimeout(5_000) {
                while (player.audioAttributes.usage != C.USAGE_ALARM) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            assertEquals(
                "android.resource://${context.packageName}/${R.raw.alarm}",
                player.getMediaItemAt(0).localConfiguration?.uri?.toString(),
            )
            assertEquals(Player.REPEAT_MODE_ONE, player.repeatMode)
        } finally {
            controller.destroy()
        }
        Unit
    }

    @Test
    fun sleepAudioUsesFullPlayerVolumeAndReconfigGuardOnRecovery() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("sleeping", 20, true, "calm", 1_000, 1_000)
        assertTrue(store.activate("sleeping"))
        val controller = Robolectric.buildService(NapAudioService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(
                Intent(context, NapAudioService::class.java)
                    .putExtra("id", "sleeping")
                    .putExtra("ringing", false),
                0,
                1,
            )
            val player = extractPlayer(service)
            withTimeout(5_000) {
                while (player.mediaItemCount == 0) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1f, player.volume, 0f)
            assertEquals(C.USAGE_MEDIA, player.audioAttributes.usage)
            assertEquals(Player.REPEAT_MODE_ONE, player.repeatMode)
            assertEquals(
                "android.resource://${context.packageName}/${SleepSound.CALM.resId}",
                player.getMediaItemAt(0).localConfiguration?.uri?.toString(),
            )

            // 模拟活动重建触发 recoverSession 再次启动同一助眠会话：不应打断正在播放的音频。
            player.seekTo(123L)
            service.onStartCommand(
                Intent(context, NapAudioService::class.java)
                    .putExtra("id", "sleeping")
                    .putExtra("ringing", false),
                0,
                2,
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(player.playWhenReady)
            assertTrue("恢复重启不得重置播放位置", player.currentPosition >= 123L)
        } finally {
            controller.destroy()
        }
        Unit
    }

    @Test
    fun ringingStartsPlaybackUsingAlarmAudioAndReleasesWakeLockOnNormalDestroy() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("ringing-audio", 20, false, "calm", 1_000, 1_000)
        assertTrue(store.activate("ringing-audio"))
        assertTrue(store.claimAlarm("ringing-audio"))
        NapScreenWake.acquire(context)
        val controller = Robolectric.buildService(NapAudioService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(
                Intent(context, NapAudioService::class.java)
                    .putExtra("id", "ringing-audio")
                    .putExtra("ringing", true),
                0,
                1,
            )
            val player = extractPlayer(service)
            withTimeout(5_000) {
                while (!player.playWhenReady) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            assertEquals(C.USAGE_ALARM, player.audioAttributes.usage)
            assertEquals(1, player.mediaItemCount)
            assertEquals(Player.REPEAT_MODE_ONE, player.repeatMode)
            assertEquals(
                "android.resource://${context.packageName}/${R.raw.alarm}",
                player.getMediaItemAt(0).localConfiguration?.uri?.toString(),
            )
        } finally {
            controller.destroy()
        }
        assertFalse("正常响铃服务销毁时应释放唤醒锁", NapScreenWake.isHeld())
    }

    @Test
    fun alarmFailureFallsBackToANotificationWithTheSystemAlarmSound() {
        val context = RuntimeEnvironment.getApplication()
        TestNotificationManagerShadow.canUseFullScreenIntentResult = true
        NapAudioService.notifyFailure(context, "fallback-session", ringing = true)
        val manager = context.getSystemService(NotificationManager::class.java)
        val notification = manager.activeNotifications.first {
            it.id == NapAudioService.ALARM_ALERT_ID
        }.notification
        assertEquals("nap_alarm_fallback", notification.channelId)

        // 渠道本身必须能出声：没声音、低优先级的兜底通知等于整次午睡静默失败。
        val channel = manager.getNotificationChannel("nap_alarm_fallback")
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertNotNull(channel.sound)

        // 兜底通知不能只是纯文字：锁屏上必须仍有关闭入口和全屏尝试。
        assertEquals(Notification.VISIBILITY_PUBLIC, notification.visibility)
        // 它是服务起不来时唯一的关闭入口，必须常驻、不能被顺手滑掉。
        assertTrue(
            "兜底响铃通知必须常驻",
            notification.flags and Notification.FLAG_ONGOING_EVENT != 0,
        )
        val actions = requireNotNull(notification.actions)
        assertTrue(actions.isNotEmpty())
        assertFalse("通知动作必须有真实图标", actions[0].icon == 0)
        assertNotNull(notification.fullScreenIntent)
    }

    @Test
    fun ringingNotificationIsVisibleOnLockScreenWithAWorkingStopAction() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        TestNotificationManagerShadow.canUseFullScreenIntentResult = true
        val store = NapStore(context)
        store.prepare("ringing-notice", 20, true, "calm", 1_000, 1_000)
        assertTrue(store.activate("ringing-notice"))
        assertTrue(store.claimAlarm("ringing-notice"))
        val controller = Robolectric.buildService(NapAudioService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(
                Intent(context, NapAudioService::class.java)
                    .putExtra("id", "ringing-notice")
                    .putExtra("ringing", true),
                0,
                1,
            )
            val manager = context.getSystemService(NotificationManager::class.java)
            val notice = awaitAlarmAlert(manager)
            // FSI 只能挂在独立投递的响铃通知上，前台服务通知保持低调。
            assertNull(shadowOf(service).lastForegroundNotification.fullScreenIntent)

            assertEquals(Notification.VISIBILITY_PUBLIC, notice.visibility)
            val actions = requireNotNull(notice.actions)
            assertTrue(actions.isNotEmpty())
            assertFalse("通知动作必须有真实图标", actions[0].icon == 0)
            val stopIntent = shadowOf(actions[0].actionIntent).savedIntent
            assertEquals(NapStopReceiver::class.java.name, stopIntent.component?.className)
            assertEquals("ringing-notice", stopIntent.getStringExtra(NapAudioService.EXTRA_SESSION_ID))

            val fullScreen = requireNotNull(notice.fullScreenIntent)
            assertEquals(
                NapRingingActivity::class.java.name,
                shadowOf(fullScreen).savedIntent.component?.className,
            )
            // contentIntent 与 fullScreenIntent 必须是两个独立的 PendingIntent。
            assertNotEquals(
                shadowOf(notice.contentIntent).savedIntent.data,
                shadowOf(fullScreen).savedIntent.data,
            )
        } finally {
            controller.destroy()
        }
        Unit
    }

    @Test
    fun stoppingRaceOrMismatchedStateNeverLeavesStaleRingingNotification() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("raced", 20, true, "calm", 1_000, 1_000)
        assertTrue(store.activate("raced"))
        assertTrue(store.claimAlarm("raced"))
        // 模拟用户在启动响铃服务前已停止会话。
        NapAlarm.stop(context, "raced")

        val controller = Robolectric.buildService(NapAudioService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(
                Intent(context, NapAudioService::class.java)
                    .putExtra("id", "raced")
                    .putExtra("ringing", true),
                0,
                1,
            )
            withTimeout(5_000) {
                while (!shadowOf(service).isStoppedBySelf) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            val manager = context.getSystemService(NotificationManager::class.java)
            assertTrue(
                "已停止的会话绝不能遗留常驻响铃通知",
                manager.activeNotifications.none { it.id == NapAudioService.ALARM_ALERT_ID },
            )
            // 终态为空还不够：必须证明响铃通知从未被投递过，而不是"先投递再取消"。
            assertFalse(
                "校验未通过前不得投递响铃通知",
                TestNotificationManagerShadow.postedNotificationIds.contains(NapAudioService.ALARM_ALERT_ID),
            )
        } finally {
            controller.destroy()
        }
        Unit
    }

    @Test
    fun playbackErrorDuringRingingPostsFallbackAndKeepsWakeLock() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("err-ring", 20, true, "calm", 1_000, 1_000)
        assertTrue(store.activate("err-ring"))
        assertTrue(store.claimAlarm("err-ring"))
        val controller = Robolectric.buildService(NapAudioService::class.java).create()
        val service = controller.get()
        service.onStartCommand(
            Intent(context, NapAudioService::class.java)
                .putExtra("id", "err-ring")
                .putExtra("ringing", true),
            0,
            1,
        )
        awaitAlarmAlert(context.getSystemService(NotificationManager::class.java))

        service.handlePlaybackError()
        assertTrue(shadowOf(service).isStoppedBySelf)
        val notice = context.getSystemService(NotificationManager::class.java).activeNotifications
            .first { it.id == NapAudioService.ALARM_ALERT_ID }.notification
        assertEquals("nap_alarm_fallback", notice.channelId)
        controller.destroy()
        assertTrue("播放失败切兜底后销毁服务不能释放兜底唤醒锁", NapScreenWake.isHeld())
    }

    @Test
    fun sleepAudioErrorAndMissingSessionIdStopServiceCleanly() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("err-sleep", 20, true, "calm", 1_000, 1_000)
        assertTrue(store.activate("err-sleep"))

        val fgsFailController = Robolectric.buildService(FailingForegroundService::class.java).create()
        val fgsFailService = fgsFailController.get()
        fgsFailService.onStartCommand(
            Intent(context, NapAudioService::class.java)
                .putExtra("id", "err-sleep")
                .putExtra("ringing", false),
            0,
            1,
        )
        assertTrue(shadowOf(fgsFailService).isStoppedBySelf)
        val manager = context.getSystemService(NotificationManager::class.java)
        val notice = manager.activeNotifications.first { it.id == NapAudioService.ALARM_ALERT_ID }.notification
        assertEquals("助眠音乐无法播放", notice.extras.getString("android.title"))
        // 助眠播放失败不影响已排好的闹钟，只是一条普通提醒：不占闹钟渠道，也不常驻。
        assertEquals("nap_info", notice.channelId)
        assertEquals(0, notice.flags and Notification.FLAG_ONGOING_EVENT)
        fgsFailController.destroy()

        val controller = Robolectric.buildService(NapAudioService::class.java).create()
        val service = controller.get()
        service.onStartCommand(Intent(context, NapAudioService::class.java), 0, 1)
        assertTrue(shadowOf(service).isStoppedBySelf)
        controller.destroy()

        val sleepErrController = Robolectric.buildService(NapAudioService::class.java).create()
        val sleepErrService = sleepErrController.get()
        sleepErrService.onStartCommand(
            Intent(context, NapAudioService::class.java)
                .putExtra("id", "err-sleep")
                .putExtra("ringing", false),
            0,
            2,
        )
        sleepErrService.handlePlaybackError()
        assertTrue(shadowOf(sleepErrService).isStoppedBySelf)
        sleepErrController.destroy()
        Unit
    }

    @Test
    fun stopReceiverStopsMatchingSessionAndIgnoresMissingOrStaleIds() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("stop-target", 20, false, "calm", 1_000, 1_000)
        assertTrue(store.activate("stop-target"))
        assertTrue(store.claimAlarm("stop-target"))
        NapScreenWake.acquire(context)
        NapAudioService.notifyFailure(context, "stop-target", ringing = true)

        // 缺少或旧的会话 id 广播不得结束当前会话。
        context.sendBroadcast(Intent(context, NapStopReceiver::class.java))
        context.sendBroadcast(
            Intent(context, NapStopReceiver::class.java).putExtra(NapAudioService.EXTRA_SESSION_ID, "stale-id"),
        )
        shadowOf(Looper.getMainLooper()).idle()
        delay(50)
        assertEquals(NapStatus.RINGING, store.current().status)
        assertTrue(NapScreenWake.isHeld())

        // 匹配的会话 id 必须完整停止并清理通知与唤醒锁。
        context.sendBroadcast(
            Intent(context, NapStopReceiver::class.java).putExtra(NapAudioService.EXTRA_SESSION_ID, "stop-target"),
        )
        val manager = context.getSystemService(NotificationManager::class.java)
        // 落盘 IDLE 与收尾清理不在同一时刻：等到通知也清空才算停止真正完成，避免读到清理中途态。
        withTimeout(5_000) {
            while (store.current().status != NapStatus.IDLE || manager.activeNotifications.isNotEmpty()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        assertFalse(NapScreenWake.isHeld())
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun cancelAlarmNotificationsClearsLeftoverRingingNotices() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(NotificationManager::class.java)
        NapAudioService.notifyFailure(context, "leftover", ringing = true)
        assertTrue(manager.activeNotifications.isNotEmpty())

        NapAudioService.cancelAlarmNotifications(context)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun fallbackNoticeWakesTheScreenEvenWithoutAnyActivity() {
        val context = RuntimeEnvironment.getApplication()
        NapScreenWake.release()
        // 服务被拒绝启动时不会有 Activity 来帮忙亮屏，兜底通知必须自己唤醒设备。
        NapAudioService.notifyFailure(context, "fallback-wake", ringing = true)
        assertTrue("兜底路径必须点亮屏幕", NapScreenWake.isHeld())
        NapScreenWake.release()
        assertFalse(NapScreenWake.isHeld())
    }

    /**
     * 完整走一遍 Android 12+ 的失败链：startForeground 抛异常 -> notifyFailure 取锁
     * -> stopSelf -> onDestroy。onDestroy 不能把兜底刚申请的锁放掉，否则屏幕刚亮即灭。
     */
    @Test
    fun foregroundStartFailureKeepsTheFallbackWakeLockAfterTeardown() {
        val context = RuntimeEnvironment.getApplication()
        NapScreenWake.release()
        val controller = Robolectric.buildService(FailingForegroundService::class.java).create()
        val service = controller.get()
        service.onStartCommand(
            Intent(context, NapAudioService::class.java)
                .putExtra("id", "fgs-fail")
                .putExtra("ringing", true),
            0,
            1,
        )
        assertTrue("前台服务启动失败时兜底通知必须点亮屏幕", NapScreenWake.isHeld())
        controller.destroy()
        assertTrue("onDestroy 不能释放兜底路径的唤醒锁", NapScreenWake.isHeld())

        NapScreenWake.release()
        assertFalse(NapScreenWake.isHeld())
    }

    @Test
    fun missedNoticeOpensMainActivityWithAnAllowedSource() {
        val context = RuntimeEnvironment.getApplication()
        NapAudioService.notifyMissed(context, "请重新打开应用")

        val notice = context.getSystemService(NotificationManager::class.java).activeNotifications
            .single { it.notification.channelId == "nap_info" }
        val saved = shadowOf(notice.notification.contentIntent).savedIntent
        assertEquals("naptimer", saved.data?.scheme)
        assertEquals("open", saved.data?.host)
    }

    @Test
    fun supersededStartIdCannotStopTheActiveRingingService() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("superseded", 20, true, "calm", 1_000, 1_000)
        assertTrue(store.activate("superseded"))
        assertTrue(store.claimAlarm("superseded"))
        val controller = Robolectric.buildService(NapAudioService::class.java).create()
        val service = controller.get()
        try {
            // 旧请求（startId=7）校验必然失败，随后被 startId=8 的有效请求取代。
            // generation 必须拦住旧请求的异步收尾：既不能停掉服务，也不能投递响铃通知。
            service.onStartCommand(
                Intent(context, NapAudioService::class.java)
                    .putExtra("id", "stale")
                    .putExtra("ringing", true),
                0,
                7,
            )
            service.onStartCommand(
                Intent(context, NapAudioService::class.java)
                    .putExtra("id", "superseded")
                    .putExtra("ringing", true),
                0,
                8,
            )
            val notice = awaitAlarmAlert(context.getSystemService(NotificationManager::class.java))
            assertEquals("nap_alarm", notice.channelId)
            assertFalse("被取代的旧请求不得停掉仍在响铃的服务", shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
        }
        NapScreenWake.release()
    }

    // 重配 guard 是四个条件的与：会话 id、音源 res、播放状态、playWhenReady。
    // 已有的 sleepAudioUsesFullPlayerVolumeAndReconfigGuardOnRecovery 只覆盖"全部满足 -> 跳过"；
    // 下面四条分别打破一个条件，钉住"任一失效都必须重配"，防止 guard 被误简化成只看 id。

    @Test
    fun reconfiguresWhenPlaybackIsPaused() = runBlocking {
        assertGuardReconfigures("guard-paused") { _, player -> player.pause() }
    }

    @Test
    fun reconfiguresWhenPlaybackStateIsIdle() = runBlocking {
        assertGuardReconfigures("guard-idle") { _, player -> player.stop() }
    }

    @Test
    fun reconfiguresWhenActiveSessionIdDiffers() = runBlocking {
        assertGuardReconfigures("guard-session") { service, _ ->
            setServiceField(service, "activeSleepSessionId", "another-session")
        }
    }

    @Test
    fun reconfiguresWhenActiveSoundResourceDiffers() = runBlocking {
        assertGuardReconfigures("guard-sound") { service, _ ->
            setServiceField(service, "activeSleepSoundRes", 0)
        }
    }

    @Test
    fun normalRingingAndFallbackUseDistinctNotificationChannels() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(NotificationManager::class.java)
        val store = NapStore(context)
        store.prepare("channel-split", 20, false, "calm", 1_000, 1_000)
        assertTrue(store.activate("channel-split"))
        assertTrue(store.claimAlarm("channel-split"))
        val controller = Robolectric.buildService(NapAudioService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(
                Intent(context, NapAudioService::class.java)
                    .putExtra("id", "channel-split")
                    .putExtra("ringing", true),
                0,
                1,
            )
            val normal = awaitAlarmAlert(manager)
            assertEquals("正常响铃由 ExoPlayer 出声，通知走无声渠道", "nap_alarm", normal.channelId)
            val normalChannel = manager.getNotificationChannel("nap_alarm")
            assertEquals(NotificationManager.IMPORTANCE_HIGH, normalChannel.importance)
            assertNull("正常响铃渠道必须静音，否则会和播放器双重出声", normalChannel.sound)

            NapAudioService.cancelAlarmNotifications(context)
            NapAudioService.notifyFailure(context, "channel-split", ringing = true)
            val fallback = manager.activeNotifications
                .single { it.id == NapAudioService.ALARM_ALERT_ID }.notification
            assertEquals("服务起不来时改走带系统闹铃音的备用渠道", "nap_alarm_fallback", fallback.channelId)
            assertNotEquals("两条路径不能共用同一个渠道", normal.channelId, fallback.channelId)
            val fallbackChannel = manager.getNotificationChannel("nap_alarm_fallback")
            assertNotNull("兜底渠道必须自带声音，否则整次午睡静默失败", fallbackChannel.sound)
            assertEquals(NotificationManager.IMPORTANCE_HIGH, fallbackChannel.importance)
        } finally {
            controller.destroy()
        }
        NapScreenWake.release()
    }

    // 服务只在该停的时候停：下面两条针对"请求还没通过读盘校验就改写服务状态"的回归。
    // 每个请求是否有效要等读盘，而 isRinging / sessionId 决定 onDestroy 放不放亮屏锁。

    @Test
    fun sleepStartOvertakenByTheAlarmRingsInsteadOfStoppingTheService() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("overtaken", 20, true, "calm", 1_000, 1_000)
        assertTrue(store.activate("overtaken"))
        val controller = Robolectric.buildService(NapAudioService::class.java).create()
        val service = controller.get()
        try {
            val player = startSleepAudio(context, service, "overtaken")
            assertEquals(C.USAGE_MEDIA, player.audioAttributes.usage)

            // recoverSession 刚发出助眠启动、闹钟就到点：这个请求读盘时同一会话已是 RINGING。
            // 当成无效请求 stopSelf() 会把紧随其后的响铃请求掐死在正在销毁的实例上。
            assertTrue(store.claimAlarm("overtaken"))
            service.onStartCommand(
                Intent(context, NapAudioService::class.java)
                    .putExtra("id", "overtaken")
                    .putExtra("ringing", false),
                0,
                2,
            )
            val alert = awaitAlarmAlert(context.getSystemService(NotificationManager::class.java))
            assertEquals("nap_alarm", alert.channelId)
            assertNotNull(alert.fullScreenIntent)
            withTimeout(5_000) {
                while (player.audioAttributes.usage != C.USAGE_ALARM) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            assertFalse("被闹铃追上的助眠请求不得停掉服务", shadowOf(service).isStoppedBySelf)
            assertEquals(
                "午睡闹钟正在响铃",
                shadowOf(service).lastForegroundNotification.extras.getString("android.title"),
            )
        } finally {
            controller.destroy()
        }
        NapScreenWake.release()
        Unit
    }

    @Test
    fun staleSleepRequestCannotTearDownAServiceThatIsAlreadyRinging() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("stale-sleep", 20, true, "calm", 1_000, 1_000)
        assertTrue(store.activate("stale-sleep"))
        assertTrue(store.claimAlarm("stale-sleep"))
        NapScreenWake.acquire(context)
        val controller = Robolectric.buildService(NapAudioService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(
                Intent(context, NapAudioService::class.java)
                    .putExtra("id", "stale-sleep")
                    .putExtra("ringing", true),
                0,
                1,
            )
            val player = extractPlayer(service)
            withTimeout(5_000) {
                while (!player.playWhenReady) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            val alertId = NapAudioService.ALARM_ALERT_ID
            val postsBefore = TestNotificationManagerShadow.postedNotificationIds.count { it == alertId }

            // 服务正在响铃时才送达的过期助眠请求：校验会把它转成响铃并重发响铃通知。
            service.onStartCommand(
                Intent(context, NapAudioService::class.java)
                    .putExtra("id", "stale-sleep")
                    .putExtra("ringing", false),
                0,
                2,
            )
            withTimeout(5_000) {
                while (TestNotificationManagerShadow.postedNotificationIds.count { it == alertId } == postsBefore) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            assertFalse("过期请求不得停掉正在响铃的服务", shadowOf(service).isStoppedBySelf)
            assertEquals(C.USAGE_ALARM, player.audioAttributes.usage)
            assertEquals(
                "午睡闹钟正在响铃",
                shadowOf(service).lastForegroundNotification.extras.getString("android.title"),
            )
            assertTrue(
                context.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == alertId },
            )
        } finally {
            controller.destroy()
        }
        // isRinging 没被过期请求改成 false，销毁时才会放开亮屏锁。
        assertFalse("过期请求不得让 onDestroy 漏放唤醒锁", NapScreenWake.isHeld())
        Unit
    }

    @Test
    fun ringingHoldsAlarmAudioFocusUntilTheServiceIsDestroyed() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("focus", 20, true, "calm", 1_000, 1_000)
        assertTrue(store.activate("focus"))
        assertTrue(store.claimAlarm("focus"))
        val audio = shadowOf(context.getSystemService(AudioManager::class.java))
        val controller = Robolectric.buildService(NapAudioService::class.java).create()
        val service = controller.get()
        var heldRequest: android.media.AudioFocusRequest? = null
        try {
            service.onStartCommand(
                Intent(context, NapAudioService::class.java)
                    .putExtra("id", "focus")
                    .putExtra("ringing", true),
                0,
                1,
            )
            val player = extractPlayer(service)
            withTimeout(5_000) {
                while (!player.playWhenReady) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            // Media3 不接管 USAGE_ALARM 的焦点：别的应用的音乐、播客要靠这把临时焦点压停。
            val request = requireNotNull(audio.lastAudioFocusRequest).audioFocusRequest
            assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, request.focusGain)
            assertEquals(android.media.AudioAttributes.USAGE_ALARM, request.audioAttributes.usage)
            heldRequest = request
        } finally {
            controller.destroy()
        }
        assertSame("服务销毁时必须放弃闹铃焦点", heldRequest, audio.lastAbandonedAudioFocusRequest)
        Unit
    }
}

/** 模拟 Android 12+ 在 Service.startForeground() 拒绝后台启动前台服务。 */
class FailingForegroundService : NapAudioService() {
    override fun beginForeground(id: Int, notification: Notification) {
        throw RuntimeException("fgs blocked")
    }
}
