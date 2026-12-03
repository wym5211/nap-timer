package com.naptimer

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/**
 * DataStore 读失败注入：用目录占住数据文件，打开目录会抛 FileNotFoundException（IOException）。
 *
 * 隔离要点：preferencesDataStore 是进程级单例，绑定到本沙箱里第一个访问它的 Context 的文件，
 * 且读成功后会内存缓存。所以每个用例都必须在任何 DataStore 访问之前占住文件——这样无论哪个
 * 用例先跑，单例都绑定到一个打不开的目录，且永远不会缓存成功值，后续每次读都重新抛 IOException。
 * 独享 sdk=26 沙箱（其它测试类用 28/34/35），避免与它们的单例串味。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class NapStoreReadFaultTest {
    private fun context(): Context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        resetNapDataStoreSingleton()
        val context = context()
        // 每个用例都从可正常读写的文件开始：上一个用例可能把文件占成目录或写成损坏内容。
        val f = File(context.filesDir, "datastore/nap.preferences_pb")
        if (f.exists()) f.delete()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        NapScreenWake.release()
    }

    private fun breakDataStoreFile(context: Context) {
        val f = File(context.filesDir, "datastore/nap.preferences_pb")
        f.parentFile?.mkdirs()
        if (f.exists()) f.delete()
        f.mkdirs()
    }

    @Test
    fun strictReadPropagatesIoFailureWhileUiStateStaysDistinct() = runBlocking {
        val context = context()
        breakDataStoreFile(context)
        val store = NapStore(context)

        var threw = false
        try {
            store.current()
        } catch (_: IOException) {
            threw = true
        }
        assertTrue("控制流读取必须把 IOException 抛给调用方，不能伪装成空闲", threw)
        assertEquals(
            "界面也必须收到可区分的失败值，而不是一个假的 IDLE 会话",
            NapStateLoad.Unavailable,
            store.state.first(),
        )
    }

    @Test
    fun uiStateKeepsRetryingInsteadOfFreezingAfterAReadFailure() = runBlocking {
        val context = context()
        breakDataStoreFile(context)
        val store = NapStore(context)

        val emissions = withTimeout(10_000) { store.state.take(2).toList() }

        assertEquals("读失败后 Flow 不能只发一次就终止，磁盘恢复时界面要能自动刷新", 2, emissions.size)
        assertTrue("读失败期间不能凭空造出 Loaded 状态", emissions.all { it == NapStateLoad.Unavailable })
    }

    @Test
    fun bootRecoveryWithUnreadableStatePostsAVisibleNotice() = runBlocking {
        val context = context()
        breakDataStoreFile(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancelAll()

        NapAlarm.recoverAfterBoot(context, NapAlarm.BootReason.REBOOT)

        val notice = manager.activeNotifications.singleOrNull()
        assertTrue("开机读失败必须留下可见提示，不能静默丢掉整个午睡", notice != null)
        assertEquals("nap_info", notice!!.notification.channelId)
        assertEquals("午睡状态异常", notice.notification.extras.getString("android.title"))
        assertTrue(notice.notification.extras.getString("android.text")!!.contains("重新打开应用"))
    }

    @Test
    fun startWithUnreadableStateReportsProblemAndSchedulesNothing() = runBlocking {
        val context = context()
        breakDataStoreFile(context)

        val problem = NapAlarm.start(context, 20, false, "calm")

        assertEquals("无法读取午睡状态，请重试", problem?.message)
        assertEquals(0, shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.size)
    }

    @Test
    fun recoverSessionWithUnreadableStateReportsProblem() = runBlocking {
        val context = context()
        breakDataStoreFile(context)

        val problem = NapAlarm.recoverSession(context)

        assertEquals("无法读取午睡状态，请重试", problem?.message)
    }

    @Test
    fun ringingServiceReadFailureFallsBackToSystemAlarmNotice() = runBlocking {
        val context = context()
        breakDataStoreFile(context)
        NapScreenWake.release()
        val controller = Robolectric.buildService(NapAudioService::class.java).create()
        try {
            controller.get().onStartCommand(
                Intent(context, NapAudioService::class.java)
                    .putExtra("id", "io-fail")
                    .putExtra("ringing", true),
                0,
                1,
            )
            val manager = context.getSystemService(NotificationManager::class.java)
            val notice = awaitAlarmAlert(manager)
            assertEquals("读失败时响铃必须走系统闹铃兜底，不能静默死掉", "nap_alarm_fallback", notice.channelId)
            assertTrue("兜底路径必须点亮屏幕", NapScreenWake.isHeld())
        } finally {
            controller.destroy()
        }
        assertTrue("兜底锁归兜底所有，服务销毁不得释放", NapScreenWake.isHeld())
        NapScreenWake.release()
    }

    @Test
    fun ringWithUnreadableStateFallsBackToSystemAlarmNotice() = runBlocking {
        val context = context()
        breakDataStoreFile(context)
        NapScreenWake.release()
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancelAll()
        val shadowApp = shadowOf(RuntimeEnvironment.getApplication())
        while (shadowApp.nextStartedService != null) {
            // 清掉前面用例留下的启动记录，下面要断言本次没有启动响铃服务。
        }

        // 到点广播读不到会话：claimAlarm 抛 IOException，必须走与"服务读失败"
        // 不同的这条兜底路径，不能静默不响，也不能假装响铃成功。
        NapAlarm.ring(context, "unreadable")

        val notice = manager.activeNotifications
            .singleOrNull { it.id == NapAudioService.ALARM_ALERT_ID }
        assertTrue("claimAlarm 读失败必须留下带关闭入口的响铃兜底通知", notice != null)
        assertEquals("nap_alarm_fallback", notice!!.notification.channelId)
        assertTrue("兜底路径必须点亮屏幕", NapScreenWake.isHeld())
        assertNull(
            "读不到会话时不能启动响铃服务，否则服务会再读一次失败并自停",
            shadowApp.nextStartedService,
        )
        NapScreenWake.release()
    }

    @Test
    fun corruptedStateFileStillRingsTheDueAlarm() = runBlocking {
        val context = context()
        // 在首次访问 DataStore 之前就写坏文件：第一个访问者会触发
        // ReplaceFileCorruptionHandler，会话连同 id 一起丢失，只剩损坏标记。
        corruptStateFile(context)

        NapAlarm.ring(context, "corrupted")

        val state = NapStore(context).current()
        assertEquals("损坏后必须重建会话，否则 claimAlarm 对不上 id 会静默不响", NapStatus.RINGING, state.status)
        assertEquals("corrupted", state.id)
        assertFalse("损坏标记消费后不能残留，否则会重复补响", state.corrupted)
        assertTrue("到点必须点亮屏幕", NapScreenWake.isHeld())
        val started = shadowOf(RuntimeEnvironment.getApplication()).nextStartedService
        assertTrue("必须启动响铃服务，而不是只留一条纯文字提示", started != null)
        assertTrue("重建会话后走的是正常响铃链路", started!!.getBooleanExtra(NapAudioService.EXTRA_RINGING, false))

        NapAlarm.stop(context, "corrupted")
        NapScreenWake.release()
    }

    private fun corruptStateFile(context: Context) {
        val f = File(context.filesDir, "datastore/nap.preferences_pb")
        f.parentFile?.mkdirs()
        f.writeBytes(byteArrayOf(0x0A, 0x0B, 0x0C, 0x0D))
    }

    @Test
    fun corruptedStateFileWarnsWhenReopeningApp() = runBlocking {
        val context = context()
        corruptStateFile(context)

        assertEquals("上次的状态文件已损坏，请重新设置午睡", NapAlarm.recoverSession(context)?.message)
    }

    @Test
    fun corruptedStateFileWarnsAfterReboot() = runBlocking {
        val context = context()
        corruptStateFile(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancelAll()

        NapAlarm.recoverAfterBoot(context, NapAlarm.BootReason.REBOOT)

        val notice = manager.activeNotifications.singleOrNull()
        assertTrue("重启清空闹钟后状态又读不回来，必须留下可见提示", notice != null)
        assertEquals("nap_info", notice!!.notification.channelId)
        assertTrue(notice.notification.extras.getString("android.text")!!.contains("重新设置"))
    }
}