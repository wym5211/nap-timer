package com.naptimer

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
// 28 覆盖 minSdk 附近行为，34/35 覆盖 targetSdk 上的精确闹钟与全屏权限分支。
@Config(sdk = [28, 34, 35])
class NapAlarmTest {
    private fun alarms(context: Context) = shadowOf(context.getSystemService(AlarmManager::class.java))

    @Before
    fun setUp() = resetNapTestState(RuntimeEnvironment.getApplication())

    @After
    fun tearDown() = resetNapTestState(RuntimeEnvironment.getApplication())

    @Test
    fun silentNapHasAStopNotificationUntilStopped() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val notifications = context.getSystemService(NotificationManager::class.java)

        assertNull(NapAlarm.start(context, 20, false, "calm"))
        val state = NapStore(context).current()
        val notice = notifications.activeNotifications.singleOrNull()
        assertNotNull(notice)
        assertEquals("正在午睡", notice!!.notification.extras.getString("android.title"))
        assertEquals(1, notice.notification.actions.size)

        NapAlarm.stop(context, state.id)
        assertEquals(0, notifications.activeNotifications.size)
    }

    @Test
    fun startingANapSchedulesOneExactElapsedAlarmAndStoppingClearsIt() = runBlocking {
        val context = RuntimeEnvironment.getApplication()

        assertNull(NapAlarm.start(context, 20, false, "calm"))
        val state = NapStore(context).current()
        val scheduled = alarms(context).scheduledAlarms.single()
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, scheduled.type)
        assertEquals(state.endElapsed, scheduled.triggerAtTime)
        val remaining = state.endElapsed - SystemClock.elapsedRealtime()
        assertTrue("remaining=$remaining", remaining in 1_199_000..1_200_000)

        NapAlarm.stop(context, state.id)
        assertEquals(0, alarms(context).scheduledAlarms.size)
    }

    @Test
    fun newSessionWaitsForPreviousServiceToStop() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val stopping = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockingContext = object : ContextWrapper(context) {
            override fun stopService(service: Intent): Boolean {
                stopping.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return super.stopService(service)
            }
        }
        assertNull(NapAlarm.start(context, 20, false, "calm"))
        val id = NapStore(context).current().id
        val stop = async(Dispatchers.IO) { NapAlarm.stop(blockingContext, id) }
        try {
            assertTrue(stopping.await(5, TimeUnit.SECONDS))
            val start = async(Dispatchers.IO) { NapAlarm.start(context, 20, false, "calm") }
            assertFalse(withTimeoutOrNull(500) { start.await(); true } ?: false)
            release.countDown()
            stop.await()
            assertNull(start.await())
            NapAlarm.stop(context, NapStore(context).current().id)
        } finally {
            release.countDown()
        }
        Unit
    }

    @Test
    fun rebootedNapWarnsThatMusicStoppedAndKeepsTheAlarm() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        val now = SystemClock.elapsedRealtime()
        store.prepare("rebooted", 20, true, "calm", 1L, System.currentTimeMillis() + 60_000)
        assertTrue(store.activate("rebooted"))

        context.sendBroadcast(Intent(context, NapBootReceiver::class.java).setAction(Intent.ACTION_BOOT_COMPLETED))
        shadowOf(Looper.getMainLooper()).idle()
        withTimeout(5_000) {
            while (store.current().endElapsed < now) delay(10)
        }
        val notifications = context.getSystemService(NotificationManager::class.java)
        val notice = withTimeout(5_000) {
            while (notifications.activeNotifications.isEmpty()) delay(10)
            notifications.activeNotifications.singleOrNull()
        }
        assertNotNull(notice)
        assertTrue(notice!!.notification.extras.getString("android.text")!!.contains("暂停"))
        assertEquals(NapStatus.ACTIVE, store.current().status)
        NapAlarm.stop(context, "rebooted")
        Unit
    }

    @Test
    fun rebootDuringPendingSetupRecoversTheNap() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("pending-reboot", 20, false, "calm", 1L, System.currentTimeMillis() + 60_000)

        context.sendBroadcast(Intent(context, NapBootReceiver::class.java).setAction(Intent.ACTION_BOOT_COMPLETED))
        shadowOf(Looper.getMainLooper()).idle()
        withTimeout(5_000) {
            while (store.current().status == NapStatus.PENDING) delay(10)
        }
        assertEquals(NapStatus.ACTIVE, store.current().status)
        NapAlarm.stop(context, "pending-reboot")
        Unit
    }

    @Test
    fun installedUpdateKeepsTheStillValidElapsedDeadline() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        val endElapsed = SystemClock.elapsedRealtime() + 120_000
        // 升级不会重置 elapsedRealtime；即便墙上时钟被前拨，单调到点时刻仍精确有效。
        val staleEndWall = System.currentTimeMillis() - 600_000 + 120_000
        store.prepare("updated", 20, false, "calm", endElapsed, staleEndWall)
        assertTrue(store.activate("updated"))
        // 升级安装会清掉已排的闹钟。
        assertEquals(0, alarms(context).scheduledAlarms.size)

        context.sendBroadcast(Intent(context, NapBootReceiver::class.java).setAction(Intent.ACTION_MY_PACKAGE_REPLACED))
        shadowOf(Looper.getMainLooper()).idle()
        withTimeout(5_000) {
            while (alarms(context).scheduledAlarms.isEmpty()) delay(10)
        }
        assertEquals("升级不能用墙上时钟覆写仍有效的单调到点时刻", endElapsed, alarms(context).scheduledAlarms.single().triggerAtTime)
        // schedule 一返回闹钟就可见，recover 的写回还在同一协程里，等它落盘再断言。
        withTimeout(5_000) {
            while (store.current().endWall == staleEndWall) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        val recovered = store.current()
        assertEquals(NapStatus.ACTIVE, recovered.status)
        assertEquals(endElapsed, recovered.endElapsed)
        assertTrue("endWall 必须随恢复一起写回，否则二次恢复会读到旧值", recovered.endWall > staleEndWall)
        NapAlarm.stop(context, "updated")
        Unit
    }

    @Test
    fun foreignExplicitBootBroadcastCannotDriveRecovery() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        val endElapsed = SystemClock.elapsedRealtime() + 120_000
        store.prepare("foreign", 20, false, "calm", endElapsed, System.currentTimeMillis() + 120_000)
        assertTrue(store.activate("foreign"))

        // 显式 Intent 按 component 投递会绕过 intent-filter；不带 action 或伪造 action
        // 的第三方广播必须被接收器直接丢弃（正向对照见 rebootedNapWarns... 等用例）。
        context.sendBroadcast(Intent(context, NapBootReceiver::class.java))
        context.sendBroadcast(Intent(context, NapBootReceiver::class.java).setAction("com.naptimer.FAKE_BOOT"))
        shadowOf(Looper.getMainLooper()).idle()
        delay(100)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(NapStatus.ACTIVE, store.current().status)
        assertEquals(endElapsed, store.current().endElapsed)
        assertEquals(0, alarms(context).scheduledAlarms.size)
        NapAlarm.stop(context, "foreign")
        Unit
    }

    @Test
    fun reopeningAppRecoversPendingSessionAndSchedulesAlarm() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("pending-reopen", 20, false, "calm", 60_000L, System.currentTimeMillis() + 60_000)

        assertNull(NapAlarm.recoverSession(context))
        assertEquals(NapStatus.ACTIVE, store.current().status)
        assertEquals(1, alarms(context).scheduledAlarms.size)
        NapAlarm.stop(context, "pending-reopen")
        Unit
    }

    @Test
    fun reopeningAppRearmsAnActiveSessionWhoseAlarmWasLost() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        val endElapsed = SystemClock.elapsedRealtime() + 120_000
        store.prepare("active-lost", 20, false, "calm", endElapsed, System.currentTimeMillis() + 120_000)
        assertTrue(store.activate("active-lost"))
        assertEquals(0, alarms(context).scheduledAlarms.size)

        assertNull(NapAlarm.recoverSession(context))
        assertEquals(NapStatus.ACTIVE, store.current().status)
        assertEquals(endElapsed, alarms(context).scheduledAlarms.single().triggerAtTime)
        NapAlarm.stop(context, "active-lost")
        Unit
    }

    @Test
    fun reopeningAppEndsAPendingSessionThatAlreadyPassed() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        val nowElapsed = SystemClock.elapsedRealtime()
        store.prepare("stale", 20, false, "calm", nowElapsed - 60_000, System.currentTimeMillis() - 60_000)

        assertEquals("上次的午睡已到点，本次未能响铃", NapAlarm.recoverSession(context)?.message)
        assertEquals(NapStatus.IDLE, store.current().status)
        assertEquals(0, alarms(context).scheduledAlarms.size)
    }

    @Test
    fun reopeningAppFallsBackToWallClockWhenElapsedIsFromAPreviousBoot() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        // 单调时刻远大于 20 分钟时长，说明它来自上一次开机（elapsedRealtime 已重置）。
        store.prepare("stale-boot", 20, false, "calm", SystemClock.elapsedRealtime() + 86_400_000, System.currentTimeMillis() + 300_000)

        assertNull(NapAlarm.recoverSession(context))
        val state = store.current()
        assertEquals(NapStatus.ACTIVE, state.status)
        val remaining = state.endElapsed - SystemClock.elapsedRealtime()
        assertTrue("remaining=$remaining", remaining in 240_000..300_000)
        NapAlarm.stop(context, state.id)
        Unit
    }

    @Test
    fun firingTheAlarmStartsTheRingingService() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("alarm", 20, false, "calm", 1_000, 1_000)
        assertTrue(store.activate("alarm"))

        context.sendBroadcast(Intent(context, NapAlarmReceiver::class.java).putExtra("id", "alarm"))
        val deadline = System.currentTimeMillis() + 5_000
        var started: Intent? = null
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            started = shadowOf(context).nextStartedService
            if (started != null && store.current().status == NapStatus.RINGING) break
            delay(10)
        }
        assertEquals(NapStatus.RINGING, store.current().status)
        assertNotNull(started)
        assertEquals(NapAudioService::class.java.name, started!!.component?.className)
        assertTrue("ringing extra", started.getBooleanExtra("ringing", false))
        assertEquals("alarm", started.getStringExtra("id"))
        NapAlarm.stop(context, "alarm")
        Unit
    }

    @Test
    fun ringFallsBackToTheSystemAlarmNoticeWhenTheAudioServiceCannotStart() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("unplayable", 20, false, "calm", 1_000, 1_000)
        assertTrue(store.activate("unplayable"))
        val brokenContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? =
                throw IllegalStateException("foreground service blocked")
        }

        NapAlarm.ring(brokenContext, "unplayable")

        val notifications = context.getSystemService(NotificationManager::class.java)
        assertEquals("nap_alarm_fallback", notifications.activeNotifications.single().notification.channelId)
        NapAlarm.stop(context, "unplayable")
        Unit
    }

    @Test
    fun rebootWithAnExpiredSessionEndsItAndLeavesANotice() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("expired-reboot", 20, false, "calm", 1L, System.currentTimeMillis() - 60_000)
        assertTrue(store.activate("expired-reboot"))

        context.sendBroadcast(Intent(context, NapBootReceiver::class.java).setAction(Intent.ACTION_BOOT_COMPLETED))
        shadowOf(Looper.getMainLooper()).idle()
        withTimeout(5_000) {
            while (store.current().status != NapStatus.IDLE) delay(10)
        }
        val notifications = context.getSystemService(NotificationManager::class.java)
        val notice = withTimeout(5_000) {
            while (notifications.activeNotifications.isEmpty()) delay(10)
            notifications.activeNotifications.single()
        }
        assertEquals("午睡已结束", notice.notification.extras.getString("android.title"))
        assertEquals("nap_info", notice.notification.channelId)
        assertTrue(notice.notification.extras.getString("android.text")!!.contains("未能响铃"))
    }

    @Test
    fun ringingWakesTheScreenAndStoppingReleasesTheWakeLock() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        NapScreenWake.release()
        val store = NapStore(context)
        store.prepare("wake", 20, false, "calm", 1_000, 1_000)
        assertTrue(store.activate("wake"))

        NapAlarm.ring(context, "wake")
        assertTrue("到点必须点亮屏幕，不能等用户按电源键", NapScreenWake.isHeld())

        NapAlarm.stop(context, "wake")
        assertFalse(NapScreenWake.isHeld())
    }

    @Test
    fun startWithSoundLaunchesAudioServiceAndKeepsAlarmIfServiceBlocked() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        assertNull(NapAlarm.start(context, 15, true, "rain"))
        val started = shadowOf(context).nextStartedService
        assertNotNull(started)
        assertEquals(NapAudioService::class.java.name, started!!.component?.className)
        assertFalse(started.getBooleanExtra(NapAudioService.EXTRA_RINGING, true))
        val firstId = NapStore(context).current().id
        assertEquals("已有进行中的午睡", NapAlarm.start(context, 15, true, "rain")?.message)
        NapAlarm.stop(context, firstId)

        val blockedContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? =
                throw IllegalStateException("blocked")
        }
        val problem = NapAlarm.start(blockedContext, 15, true, "rain")
        assertEquals("闹钟已设置，但助眠音乐无法启动", problem?.message)
        assertEquals(NapStatus.ACTIVE, NapStore(context).current().status)
        assertEquals(1, alarms(context).scheduledAlarms.size)
        NapAlarm.stop(context, NapStore(context).current().id)
        Unit
    }

    @Test
    fun scheduleRuntimeFailureRollsBackSessionAndAlarm() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        var alarmChecks = 0
        val failingScheduleContext = object : ContextWrapper(context) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.ALARM_SERVICE) {
                    alarmChecks++
                    // 第 1 次在 canSchedule(context) 正常返回，第 2 次在 schedule() 抛出 RuntimeException 模拟排钟失败，后续 cancel() 正常。
                    if (alarmChecks == 2) return null
                }
                return super.getSystemService(name)
            }
        }
        val problem = NapAlarm.start(failingScheduleContext, 20, false, "calm")
        assertEquals("设置闹钟失败，请重试", problem?.message)
        assertEquals(NapStatus.IDLE, NapStore(context).current().status)
        assertEquals(0, alarms(context).scheduledAlarms.size)
    }

    @Test
    fun ringIgnoresStaleIdAndStopsOldSleepServiceBeforeFallback() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("current", 20, true, "calm", 1_000, 1_000)
        assertTrue(store.activate("current"))

        NapAlarm.ring(context, "old-id")
        assertFalse("旧 id 响铃不得获取唤醒锁", NapScreenWake.isHeld())
        assertEquals(NapStatus.ACTIVE, store.current().status)

        var stoppedService = false
        val brokenContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? =
                throw IllegalStateException("blocked")

            override fun stopService(name: Intent): Boolean {
                if (name.component?.className == NapAudioService::class.java.name) stoppedService = true
                return super.stopService(name)
            }
        }
        NapAlarm.ring(brokenContext, "current")
        assertTrue("走兜底前应先停止旧的助眠音乐服务", stoppedService)
        val alert = context.getSystemService(NotificationManager::class.java).activeNotifications
            .single { it.id == NapAudioService.ALARM_ALERT_ID }
        assertEquals("nap_alarm_fallback", alert.notification.channelId)
        NapAlarm.stop(context, "current")
        Unit
    }

    @Test
    fun expiredRecoverSessionCleansUpLeftoverSessionNotification() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        val nowElapsed = SystemClock.elapsedRealtime()
        store.prepare("expired-with-notice", 20, false, "calm", nowElapsed - 5_000, System.currentTimeMillis() - 5_000)
        assertTrue(store.activate("expired-with-notice"))
        NapAudioService.notifySession(context, "expired-with-notice", "静音午睡中")
        val notifications = context.getSystemService(NotificationManager::class.java)
        assertEquals(1, notifications.activeNotifications.size)

        assertEquals("上次的午睡已到点，本次未能响铃", NapAlarm.recoverSession(context)?.message)
        assertEquals(NapStatus.IDLE, store.current().status)
        assertEquals(0, notifications.activeNotifications.size)
    }

    @Test
    fun recoverAfterBootCleansUpRingingAndLeavesIdleUntouched() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        NapAlarm.recoverAfterBoot(context, NapAlarm.BootReason.REBOOT)
        assertEquals(NapStatus.IDLE, NapStore(context).current().status)

        val store = NapStore(context)
        store.prepare("ring-boot", 20, false, "calm", 1_000, 1_000)
        assertTrue(store.activate("ring-boot"))
        assertTrue(store.claimAlarm("ring-boot"))
        NapScreenWake.acquire(context)
        NapAudioService.notifyFailure(context, "ring-boot", ringing = true)

        NapAlarm.recoverAfterBoot(context, NapAlarm.BootReason.REBOOT)
        assertEquals(NapStatus.IDLE, store.current().status)
        assertFalse(NapScreenWake.isHeld())
        assertTrue(context.getSystemService(NotificationManager::class.java).activeNotifications.isEmpty())
    }

    @Test
    fun reopeningAppFallsBackToWallClockWhenBootCountChangesEvenIfElapsedStillInRange() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 10)
        val store = NapStore(context)
        val nowElapsed = SystemClock.elapsedRealtime()
        // endElapsed 仍在 1..30 分钟区间内，但开机次数已从 10 变成 11，且墙上时钟早已过期。
        store.prepare(
            id = "reboot-same-uptime",
            minutes = 30,
            sound = false,
            soundId = "calm",
            endElapsed = nowElapsed + 1_200_000,
            endWall = System.currentTimeMillis() - 60_000,
            bootCount = 10,
        )
        assertTrue(store.activate("reboot-same-uptime"))
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 11)

        val problem = NapAlarm.recoverSession(context)
        assertEquals("上次的午睡已到点，本次未能响铃", problem?.message)
        assertEquals(NapStatus.IDLE, store.current().status)
        assertEquals(0, alarms(context).scheduledAlarms.size)
    }

    @Test
    fun missingBootCountStillTrustsElapsedDeadlineWhenWallClockIsMovedBack() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        val store = NapStore(context)
        val endElapsed = SystemClock.elapsedRealtime() + 120_000
        // BOOT_COUNT 不可用时不得靠墙上时钟反推"是否重启"：时间被前拨也不该让
        // 同次开机的倒计时跳变，这里必须仍用保存的单调到点时刻补排。
        val staleEndWall = System.currentTimeMillis() - 600_000 + 120_000
        store.prepare("no-boot-count", 20, false, "calm", endElapsed, staleEndWall)
        assertTrue(store.activate("no-boot-count"))

        assertNull(NapAlarm.recoverSession(context))
        assertEquals(endElapsed, alarms(context).scheduledAlarms.single().triggerAtTime)
        NapAlarm.stop(context, "no-boot-count")
        Unit
    }

    @Test
    fun stoppingAnUnknownSessionIsANoOpNotAFailure() = runBlocking {
        // 旧 id 或已空闲：正常空操作，不能被当成"停止失败"让界面留在错误提示里。
        assertNull(NapAlarm.stop(RuntimeEnvironment.getApplication(), "no-such-session"))
        Unit
    }

    @Test
    fun updatedPackageWithAnExpiredSessionExplainsTheRealCause() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("expired-update", 20, false, "calm", 1L, System.currentTimeMillis() - 60_000)
        assertTrue(store.activate("expired-update"))

        context.sendBroadcast(Intent(context, NapBootReceiver::class.java).setAction(Intent.ACTION_MY_PACKAGE_REPLACED))
        shadowOf(Looper.getMainLooper()).idle()
        withTimeout(5_000) {
            while (store.current().status != NapStatus.IDLE) delay(10)
        }
        val notifications = context.getSystemService(NotificationManager::class.java)
        val notice = withTimeout(5_000) {
            while (notifications.activeNotifications.isEmpty()) delay(10)
            notifications.activeNotifications.single()
        }
        val text = notice.notification.extras.getString("android.text")
        assertTrue("升级安装不等于重启，文案要说清原因：$text", text!!.contains("应用升级期间已到点"))
        assertFalse("没有重启就不能提重启：$text", text.contains("重启"))
    }

    @Test
    fun updatedPackageWarnsThatMusicPausedWithoutMentioningReboot() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare(
            "updated-sound",
            20,
            true,
            "calm",
            SystemClock.elapsedRealtime() + 120_000,
            System.currentTimeMillis() + 120_000,
        )
        assertTrue(store.activate("updated-sound"))

        context.sendBroadcast(Intent(context, NapBootReceiver::class.java).setAction(Intent.ACTION_MY_PACKAGE_REPLACED))
        shadowOf(Looper.getMainLooper()).idle()
        val notifications = context.getSystemService(NotificationManager::class.java)
        val notice = withTimeout(5_000) {
            while (notifications.activeNotifications.isEmpty()) delay(10)
            notifications.activeNotifications.singleOrNull()
        }
        // 升级恢复不自动续播助眠音乐，只留一条会话通知说明闹钟仍在。
        assertEquals("应用升级后助眠音乐已暂停，闹钟仍在运行", notice!!.notification.extras.getString("android.text"))
        assertEquals(NapStatus.ACTIVE, store.current().status)
        NapAlarm.stop(context, "updated-sound")
        Unit
    }
}
