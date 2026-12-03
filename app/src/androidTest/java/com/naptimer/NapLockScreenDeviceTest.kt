package com.naptimer

import android.content.Intent
import android.os.SystemClock
import android.view.WindowManager
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 锁屏 / 息屏场景的设备侧契约。
 *
 * 设计文档第四节要求「锁屏或切到后台：到点时按系统允许的方式提醒」，并在验收说明里
 * 明确「模拟器测试不能代替真机验证」。这个类做的就是 Robolectric 无法覆盖的那一层：
 * 屏幕是否真的被点亮、通知在锁屏是否公开可见、响铃界面是否声明了越过 Keyguard 的标志。
 * 三条用例都不启动 NapAudioService，避免跨进程 DataStore 实例互相干扰。
 */
@RunWith(AndroidJUnit4::class)
class NapLockScreenDeviceTest {

    @After
    fun tearDown() {
        NapScreenWake.release()
        DeviceSupport.notifications().cancelAll()
        DeviceSupport.pressPower()
    }

    /** 最关键的一条：PARTIAL_WAKE_LOCK + ACQUIRE_CAUSES_WAKEUP 会被系统忽略，锁屏到点会静默。 */
    @Test
    fun screenWakeLockActuallyWakesAnAsleepDevice() {
        if (DeviceSupport.screenOn()) DeviceSupport.pressPower()
        assertTrue(
            "设备没有进入息屏状态，无法验证亮屏；真机请确认未开启「充电时保持唤醒」",
            DeviceSupport.waitUntil { !DeviceSupport.screenOn() },
        )

        NapScreenWake.acquire(DeviceSupport.context)

        assertTrue("响铃必须持有唤醒锁", NapScreenWake.isHeld())
        assertTrue(
            "FULL_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP 没有点亮屏幕：息屏到点会静默不响",
            DeviceSupport.waitUntil { DeviceSupport.screenOn() },
        )
        assertTrue("点亮后必须继续保持亮屏", NapScreenWake.isHeld())
    }

    /**
     * full-screen intent 被系统降级成 heads-up 时的兜底：通知必须仍能在锁屏看见、
     * 自带系统闹铃音、并带可直接点按的关闭入口（VISIBILITY_PUBLIC 才不会被隐藏内容）。
     */
    @Test
    fun lockscreenFallbackNoticeStaysPublicWithStopActionAndAlarmSound() {
        val context = DeviceSupport.context
        NapAudioService.notifyFailure(context, "device-lockscreen", ringing = true)

        // 不用 NotificationManager.getActiveNotifications()：instrumentation 进程里它会因
        // NotificationManagerService 的 caller 过滤返回空，即使通知已经在系统里（实测如此）。
        // dumpsys notification 是系统级黑盒观测，断言的是"锁屏上真正看到的东西"，比读
        // 代码传给 Builder 的参数更有说服力，也不受测试进程 UID 影响。
        // notify() 经 NotificationManagerService 的 handler 异步入队，单次 dump 可能抓得太早
        // （实测重装 APK 后偶发）。轮询等它真正落地，避免把时序抖动误判成"没投递"。
        var dump = ""
        val posted = DeviceSupport.waitUntil(8_000L) {
            dump = DeviceSupport.shell("dumpsys notification --noredact")
            dump.contains("channel=nap_alarm_fallback")
        }
        assertTrue("兜底响铃通知必须实际投递到系统通知栏（dumpsys notification）", posted)
        val record = dump.lineSequence().firstOrNull { it.contains("channel=nap_alarm_fallback") }
        assertNotNull("兜底响铃通知必须实际投递到系统通知栏（dumpsys notification）", record)
        assertTrue("通知必须属于本应用", dump.contains("pkg=com.naptimer"))
        assertTrue("兜底通知必须在锁屏公开可见（vis=PUBLIC）", record!!.contains("vis=PUBLIC"))
        assertTrue(
            "锁屏上必须能直接关闭闹钟，而不是只留一条纯文字通知",
            dump.contains("\"关闭闹钟\""),
        )
        val channel = dump.lineSequence().firstOrNull { it.contains("mId='nap_alarm_fallback'") }
        assertNotNull("兜底渠道必须已创建", channel)
        assertTrue(
            "兜底渠道必须自带系统闹铃音，否则前台服务起不来时整次午睡无声",
            channel!!.contains("mSound=content://"),
        )
        if (NapAudioService.canUseFullScreenIntent(context)) {
            assertTrue(
                "有全屏权限时兜底通知仍要挂 full-screen intent",
                dump.contains("fullscreenIntent=PendingIntent"),
            )
        }
    }

    /**
     * 响铃界面必须真的到前台并保持亮屏。
     *
     * 注意：API 27+ 的 setShowWhenLocked / setTurnScreenOn 走 Activity token 告知系统，
     * 不会写进本地 window.attributes.flags，所以这里不断言那两个 flag；Manifest 里的
     * showWhenLocked / turnScreenOn 静态声明由 scripts/verify-device-scenarios.sh 用
     * aapt dump xmltree 单独校验，锁屏可见性本身留给脚本的黑盒 dumpsys 检查与真机人工验收。
     */
    @Test
    fun ringingActivityKeepsScreenOnAndStaysResumed() {
        val id = "device-lockscreen"
        val context = DeviceSupport.context
        // 会话不是 RINGING 时 RingingScreen 会按设计立刻 finish()；先把会话置成 RINGING，
        // 否则测的其实是"界面自己关掉了"而不是响铃界面本身。
        armRingingSession(id)
        try {
            val intent = Intent(context, NapRingingActivity::class.java)
                .putExtra(NapAudioService.EXTRA_SESSION_ID, id)
            ActivityScenario.launch<NapRingingActivity>(intent).use { scenario ->
                scenario.onActivity { activity ->
                    val flags = activity.window.attributes.flags
                    assertTrue(
                        "响铃界面必须 FLAG_KEEP_SCREEN_ON 保持亮屏",
                        flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0,
                    )
                    assertTrue("onCreate 必须续期亮屏锁", NapScreenWake.isHeld())
                }
                assertEquals("响铃界面必须真的处于前台 RESUMED", Lifecycle.State.RESUMED, scenario.state)
            }
        } finally {
            runBlocking { NapAlarm.stop(context, id) }
        }
    }

    /**
     * 锁屏上不能残留"已经不存在的响铃"：用户从通知关闭后，界面必须自行消失。
     * 这条同时钉住上一条用例的 setup 前提——不准备 RINGING 会话，Activity 会立刻结束。
     */
    @Test
    fun staleRingingActivityFinishesItselfInsteadOfStayingOnLockscreen() {
        val context = DeviceSupport.context
        runBlocking { NapStore(context).finish("stale-lockscreen") }
        val intent = Intent(context, NapRingingActivity::class.java)
            .putExtra(NapAudioService.EXTRA_SESSION_ID, "stale-lockscreen")
        ActivityScenario.launch<NapRingingActivity>(intent).use { scenario ->
            assertTrue(
                "会话已不是 RINGING 时，锁屏上的响铃界面必须自行结束",
                DeviceSupport.waitUntil { scenario.state == Lifecycle.State.DESTROYED },
            )
        }
    }

    private fun armRingingSession(id: String) = runBlocking {
        val store = NapStore(DeviceSupport.context)
        store.prepare(
            id = id,
            minutes = 5,
            sound = false,
            soundId = SleepSound.CALM.id,
            endElapsed = SystemClock.elapsedRealtime() + 300_000L,
            endWall = System.currentTimeMillis() + 300_000L,
        )
        assertTrue("测试前置：会话必须能进入 RINGING", store.claimAlarm(id))
    }
}
