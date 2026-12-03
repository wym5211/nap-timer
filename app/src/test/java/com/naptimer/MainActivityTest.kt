package com.naptimer

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * MainActivity 因为 LAUNCHER 必须 exported，onNewIntent 是外部 Intent 唯一能进入
 * 会话状态机的入口。这里用真实 Activity 驱动它：只断言入口的行为与副作用，
 * 不依赖 Compose 的渲染结果。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34, 35], shadows = [TestNotificationManagerShadow::class])
class MainActivityTest {
    private fun context(): Context = RuntimeEnvironment.getApplication()
    private fun alarms() = shadowOf(context().getSystemService(AlarmManager::class.java))

    @Before
    fun setUp() = resetNapTestState(context())

    @After
    fun tearDown() = resetNapTestState(context())

    /**
     * onCreate 的 LaunchedEffect(Unit) 也会跑一次恢复，但只组合一次。
     * 先放一个 warmup 会话让它有机会执行并主动停止，之后准备好的 PENDING 会话
     * 就只由被测的 onNewIntent 决定命运，避免冷启动恢复污染断言。
     */
    private suspend fun launchIdleActivity(store: NapStore): ActivityController<MainActivity> {
        val context = context()
        store.prepare(
            "warmup", 20, false, "calm",
            SystemClock.elapsedRealtime() + 120_000,
            System.currentTimeMillis() + 120_000,
        )
        assertTrue(store.activate("warmup"))
        // 只走到 CREATED：ComposeView 还没 attach 到 window，不会触发组合。
        // 这样测的是 onNewIntent 这个入口本身，不需要把 Compose 渲染拖进 Robolectric；
        // 上面的 warmup 会话仍保证「即使首次组合发生，也不会污染后面的断言」。
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        shadowOf(Looper.getMainLooper()).idle()
        NapAlarm.stop(context, "warmup")
        assertEquals(NapStatus.IDLE, store.current().status)
        return controller
    }

    private suspend fun preparePending(store: NapStore, id: String) {
        store.prepare(
            id, 20, false, "calm",
            SystemClock.elapsedRealtime() + 120_000,
            System.currentTimeMillis() + 120_000,
        )
        assertEquals(NapStatus.PENDING, store.current().status)
        assertEquals("前置条件：这个会话的闹钟此刻是丢的", 0, alarms().scheduledAlarms.size)
    }

    @Test
    fun allowedOpenIntentRearmsTheLostAlarm() = runBlocking {
        val context = context()
        val store = NapStore(context)
        val controller = launchIdleActivity(store)
        try {
            val id = "open-intent"
            preparePending(store, id)

            // 本应用通知的回跳：singleTop 下走 onNewIntent，必须重新校验并补排闹钟，
            // 否则界面会持续倒数一个已经不会响的午睡。
            controller.newIntent(
                Intent(context, MainActivity::class.java)
                    .setData(Uri.parse("naptimer://open/$id")),
            )

            withTimeout(5_000) {
                while (store.current().status != NapStatus.ACTIVE || alarms().scheduledAlarms.isEmpty()) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            assertEquals(NapStatus.ACTIVE, store.current().status)
            assertEquals(1, alarms().scheduledAlarms.size)

            // 状态与闹钟在 recoverSession 中途就可见了，但 sessionMutex 要等恢复协程
            // 走完 resumeSession 才释放。必须等它彻底结束再销毁 Activity，否则
            // NonCancellable 的恢复协程仍持有锁，而 tearDown 的 NapAlarm.stop 在
            // 同一个 Robolectric 主线程上 runBlocking 会与之互等死锁。
            val manager = context.getSystemService(NotificationManager::class.java)
            withTimeout(5_000) {
                while (manager.activeNotifications.none { it.notification.channelId == "nap_playback" }) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            repeat(3) { shadowOf(Looper.getMainLooper()).idle() }
            NapAlarm.stop(context, id)
        } finally {
            controller.destroy()
        }
        Unit
    }

    @Test
    fun foreignIntentsCannotDriveSessionRecovery() = runBlocking {
        val context = context()
        val store = NapStore(context)
        val controller = launchIdleActivity(store)
        try {
            val id = "foreign-intent"
            preparePending(store, id)
            // 无 data、外部 scheme、以及本应用 scheme 但非 open 的 host，都不该放行。
            controller.newIntent(Intent(context, MainActivity::class.java))
            controller.newIntent(
                Intent(context, MainActivity::class.java)
                    .setData(Uri.parse("https://example.com/open/$id")),
            )
            controller.newIntent(
                Intent(context, MainActivity::class.java)
                    .setData(Uri.parse("naptimer://settings/$id")),
            )
            shadowOf(Looper.getMainLooper()).idle()
            delay(100)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals("外部 Intent 不得把 PENDING 会话恢复成 ACTIVE", NapStatus.PENDING, store.current().status)
            assertEquals("外部 Intent 不得补排闹钟", 0, alarms().scheduledAlarms.size)
            NapAlarm.stop(context, id)
        } finally {
            controller.destroy()
        }
        Unit
    }
}
