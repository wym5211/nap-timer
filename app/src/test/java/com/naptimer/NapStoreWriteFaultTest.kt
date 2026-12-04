package com.naptimer

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.io.File

/**
 * DataStore 写失败注入：先正常建立会话并排钟，再用目录占住数据文件，使 finish 的落盘失败。
 *
 * 写盘绕过内存缓存，所以即便会话已缓存，占住文件后 edit 仍会抛 IOException。独享
 * sdk=26 + TestNotificationManagerShadow 沙箱（与读失败类的无 shadow 配置不同），保证本类
 * 自己绑定 DataStore 单例，start 写到的就是随后被占住的那个文件。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], shadows = [TestNotificationManagerShadow::class])
class NapStoreWriteFaultTest {
    private fun context(): Context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        resetNapDataStoreSingleton()
        val context = context()
        // 上一个用例可能把数据文件占成目录，每个用例都从可写的干净文件开始。
        val f = File(context.filesDir, "datastore/nap.preferences_pb")
        if (f.exists()) f.delete()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        NapScreenWake.release()
        // ShadowAlarmManager 的精确闹钟开关是进程级静态状态，不能依赖上一个用例替我们打开。
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        NapStore.transientFinishFailures.set(0)
    }

    @After
    fun tearDown() {
        NapStore.transientFinishFailures.set(0)
        NapScreenWake.release()
    }

    @Test
    fun stopWhenFinishCannotPersistKeepsAlarmArmedAndPostsRetryNotice() = runBlocking {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val context = context()
        assertEquals(null, NapAlarm.start(context, 20, false, "calm"))
        val id = NapStore(context).current().id
        assertTrue(id.isNotEmpty())
        assertEquals(1, shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.size)

        // 占住文件：停止标记写不进磁盘。
        val f = File(context.filesDir, "datastore/nap.preferences_pb")
        f.delete()
        f.mkdirs()

        val problem = NapAlarm.stop(context, id)

        // 磁盘仍是进行中，闹钟必须保留，否则用户明确停掉的午睡会在原定时间再次响铃。
        assertEquals(
            "停止落盘失败时不得取消闹钟，保持与磁盘状态一致",
            1,
            shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.size,
        )
        // 调用方只凭返回值决定页面去留：没保存成功必须如实返回，不能被当成已停止。
        assertEquals("停止未能保存，闹钟仍会按时响铃，请重试停止", problem?.message)
        val notice = context.getSystemService(NotificationManager::class.java).activeNotifications
            .firstOrNull { it.notification.extras.getString("android.title") == "停止失败" }
        assertTrue("停止失败必须留下重试提示", notice != null)
        assertEquals("nap_info", notice!!.notification.channelId)
        assertEquals("通知与返回的提示必须是同一句话", problem!!.message, notice.notification.extras.getString("android.text"))
    }

    @Test
    fun startRollbackWhenFinishCannotPersistKeepsDiskAndAlarmConsistent() = runBlocking {
        val context = context()
        val dataFile = File(context.filesDir, "datastore/nap.preferences_pb")
        var alarmServiceLookups = 0
        val failingScheduleContext = object : ContextWrapper(context) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.ALARM_SERVICE) {
                    alarmServiceLookups++
                    if (alarmServiceLookups == 2) {
                        // prepare 已落 PENDING，排钟前把数据文件占住：之后的结束标记也写不进磁盘。
                        dataFile.delete()
                        dataFile.mkdirs()
                        return null
                    }
                }
                return super.getSystemService(name)
            }
        }

        val problem = NapAlarm.start(failingScheduleContext, 20, false, "calm")

        assertEquals("写盘失败必须说清状态未保存，不能谎报一次普通的设置失败", "午睡状态未能保存，请重新打开应用", problem?.message)
        assertEquals(
            "结束标记写不进磁盘时不得再取消闹钟：磁盘仍是 PENDING，取消后重开应用会补排一个用户以为不存在的午睡",
            2,
            alarmServiceLookups,
        )
        val manager = context.getSystemService(NotificationManager::class.java)
        val notice = manager.activeNotifications
            .firstOrNull { it.notification.extras.getString("android.title") == "午睡状态异常" }
        assertTrue("回滚写失败必须留下持久提示，不能只弹一次 Toast", notice != null)
        assertEquals("nap_info", notice!!.notification.channelId)
    }

    @Test
    fun stopWhenFinishCannotPersistClearsRingingScreenAndAlarmNotifications() = runBlocking {
        val context = context()
        assertEquals(null, NapAlarm.start(context, 20, false, "calm"))
        val id = NapStore(context).current().id
        assertTrue(NapStore(context).claimAlarm(id))
        NapScreenWake.acquire(context)
        NapAudioService.notifyFailure(context, id, ringing = true)
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue(
            "前置条件：响铃通知与亮屏锁都存在",
            manager.activeNotifications.any { it.id == NapAudioService.ALARM_ALERT_ID },
        )
        assertTrue(NapScreenWake.isHeld())

        val f = File(context.filesDir, "datastore/nap.preferences_pb")
        f.delete()
        f.mkdirs()

        val problem = NapAlarm.stop(context, id)

        // 闹铃已经响过，再说"仍会按时响铃"只会误导。
        assertEquals("停止未能保存，请重试停止", problem?.message)
        assertEquals(
            "写盘失败时闹钟仍要与磁盘的 RINGING 保持一致，不能被取消",
            1,
            shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.size,
        )
        assertFalse("停止未落盘后不能把屏幕一直点亮", NapScreenWake.isHeld())
        assertTrue(
            "锁屏上不能留着用户已经按过停止的响铃通知",
            manager.activeNotifications.none { it.id == NapAudioService.ALARM_ALERT_ID },
        )
        val retry = manager.activeNotifications
            .firstOrNull { it.notification.extras.getString("android.title") == "停止失败" }
        assertTrue("停止失败仍要留下重试提示", retry != null)
        assertEquals("nap_info", retry!!.notification.channelId)
    }

    @Test
    fun bootRecoveryWithUnpersistableFinishLeavesAlarmAndSessionUntouched() = runBlocking {
        val context = context()
        assertNull(NapAlarm.start(context, 20, false, "calm"))
        val store = NapStore(context)
        val id = store.current().id
        val alarms = shadowOf(context.getSystemService(AlarmManager::class.java))
        assertEquals(1, alarms.scheduledAlarms.size)

        // 保持同一个 id，只把墙上时钟目标改成已过期：开机恢复算出 target=null，
        // 从而进入 finishAndNotify，而不是 restoreAlarm 的成功路径。
        store.prepare(
            id = id,
            minutes = 20,
            sound = false,
            soundId = "calm",
            endElapsed = SystemClock.elapsedRealtime() + 120_000,
            endWall = System.currentTimeMillis() - 60_000,
        )
        assertTrue(store.activate(id))
        NapAudioService.notifySession(context, id, "静音午睡中")
        val manager = context.getSystemService(NotificationManager::class.java)

        // finishSafely 的两次 finish 都写不进磁盘 -> null 分支。
        NapStore.transientFinishFailures.set(2)

        NapAlarm.recoverAfterBoot(context, NapAlarm.BootReason.REBOOT)

        val notice = manager.activeNotifications
            .firstOrNull { it.notification.extras.getString("android.title") == "午睡状态异常" }
        assertTrue("结束标记没落盘时必须明确说明状态未保存，不能只说未能响铃", notice != null)
        assertEquals("nap_info", notice!!.notification.channelId)
        assertEquals("午睡状态未能保存，请重新打开应用", notice.notification.extras.getString("android.text"))
        assertEquals("磁盘状态仍是进行中", NapStatus.ACTIVE, store.current().status)
        assertEquals("null 分支不得取消闹钟：清理只会制造与磁盘不一致", 1, alarms.scheduledAlarms.size)
        assertTrue(
            "null 分支不做收尾，会话通知必须仍在，证明没有误走 cleanupSession",
            manager.activeNotifications.any { it.notification.channelId == "nap_playback" },
        )
        assertEquals("两次注入的故障都应被消耗", 0, NapStore.transientFinishFailures.get())
    }

    @Test
    fun stopRetriesATransientFinishFailureAndCompletesCleanup() = runBlocking {
        val context = context()
        assertNull(NapAlarm.start(context, 20, false, "calm"))
        val store = NapStore(context)
        val id = store.current().id
        val alarms = shadowOf(context.getSystemService(AlarmManager::class.java))
        assertEquals(1, alarms.scheduledAlarms.size)

        // 只失败一次：finishSafely 的重试必须让停止走完整的成功收尾，而不是降级成
        // "停止未保存" 的保留闹钟分支。删掉重试逻辑这条用例就会失败。
        NapStore.transientFinishFailures.set(1)
        assertNull("重试成功后不得向调用方报停止失败", NapAlarm.stop(context, id))

        assertEquals("瞬时写故障重试成功后必须落到 IDLE", NapStatus.IDLE, store.current().status)
        assertEquals("重试成功后要按正常停止流程取消闹钟", 0, alarms.scheduledAlarms.size)
        val manager = context.getSystemService(NotificationManager::class.java)
        assertFalse(
            "不能因为第一次瞬时失败就误报停止失败",
            manager.activeNotifications.any { it.notification.extras.getString("android.title") == "停止失败" },
        )
        assertTrue("成功停止后通知要清干净", manager.activeNotifications.isEmpty())
        assertEquals("故障应恰好被消耗一次", 0, NapStore.transientFinishFailures.get())
    }
}