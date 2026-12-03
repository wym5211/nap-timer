package com.naptimer

import android.os.SystemClock
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Properties

/**
 * 重启 / 升级恢复的设备侧验证。
 *
 * Robolectric 里的 AlarmManager 是 shadow：只能看到"调用了 setExactAndAllowWhileIdle"，
 * 不能证明系统里真的挂着一个会唤醒设备的闹钟。这个类把恢复链路跑到真 AlarmManager 上，
 * 并用 dumpsys alarm 反查结果。
 *
 * 跨真重启的两条用例由 scripts/verify-device-scenarios.sh 分阶段驱动：
 *   stage=arm    重启前准备一个 ACTIVE 会话
 *   stage=verify 重启后校验状态和闹钟是否恢复
 * 缺少 stage 参数时自动跳过，保证 connectedDebugAndroidTest 单独跑也是绿的。
 */
@RunWith(AndroidJUnit4::class)
class NapBootRecoveryDeviceTest {
    private val context get() = DeviceSupport.context

    private fun newSession(minutes: Int = 5): NapState = runBlocking {
        // 脚本可能重跑（上次重启验证中断会留下 ACTIVE 会话），先幂等清理，
        // 否则 NapAlarm.start 会直接返回"已有进行中的午睡"。
        val store = NapStore(context)
        val leftover = store.current()
        if (leftover.id.isNotEmpty()) NapAlarm.stop(context, leftover.id)
        val problem = NapAlarm.start(context, minutes, sound = false, soundId = SleepSound.CALM.id)
        assertEquals("精确闹钟权限未授予：脚本需先执行 appops set SCHEDULE_EXACT_ALARM allow", null, problem)
        store.current().also {
            assertEquals("会话必须已进入 ACTIVE", NapStatus.ACTIVE, it.status)
        }
    }

    private fun dispose(state: NapState) = runBlocking {
        NapAlarm.stop(context, state.id)
    }

    /** 设计文档：设备重启清除已排闹钟，未到点要按剩余时间重新安排，不自动补响。 */
    @Test
    fun rebootRecoveryRearmsARealSystemAlarmWithoutShiftingTheWallClockDeadline() {
        assumeTrue(
            "需要精确闹钟权限，请先跑 scripts/verify-device-scenarios.sh 授权",
            NapAlarm.canSchedule(context),
        )
        val before = newSession()
        try {
            runBlocking { NapAlarm.recoverAfterBoot(context, NapAlarm.BootReason.REBOOT) }

            val after = runBlocking { NapStore(context).current() }
            assertEquals("恢复不得换掉会话", before.id, after.id)
            assertEquals("恢复后仍应是进行中", NapStatus.ACTIVE, after.status)
            // endWall 恢复时由 currentTimeMillis + remainingMillis(elapsedRealtime) 重算，
            // 两次时钟采样跨过 1ms 就会产生 1ms 偏差（实测复现），不是时基被改写。
            assertTrue(
                "墙上时钟目标不能被重启恢复改动（偏差 ${kotlin.math.abs(after.endWall - before.endWall)} ms）",
                kotlin.math.abs(after.endWall - before.endWall) < 1_000L,
            )
            assertTrue(
                "恢复后的到点时刻必须落在设定时长之内",
                after.endElapsed - android.os.SystemClock.elapsedRealtime() in 1L..before.minutes * 60_000L,
            )
            assertTrue(
                "真系统 AlarmManager 里必须重新挂上本应用的闹钟（dumpsys alarm 未找到 com.naptimer）",
                DeviceSupport.hasScheduledAlarm(),
            )
        } finally {
            dispose(before)
        }
    }

    /** 设计文档：升级安装不重置单调时钟，用 endWall 覆写会让用户提前或延后被叫醒。 */
    @Test
    fun packageUpdatedRecoveryKeepsTheElapsedRealtimeDeadline() {
        assumeTrue("需要精确闹钟权限", NapAlarm.canSchedule(context))
        val before = newSession()
        try {
            runBlocking { NapAlarm.recoverAfterBoot(context, NapAlarm.BootReason.PACKAGE_UPDATED) }

            val after = runBlocking { NapStore(context).current() }
            assertEquals(NapStatus.ACTIVE, after.status)
            assertTrue(
                "同次开机内升级不得改用墙上时钟重算（偏差 ${kotlin.math.abs(after.endWall - before.endWall)} ms）",
                kotlin.math.abs(after.endWall - before.endWall) < 1_000L,
            )
            assertTrue(
                "升级恢复必须继续沿用原单调时基（允许 1s 重排误差）",
                kotlin.math.abs(after.endElapsed - before.endElapsed) < 1_000L,
            )
        } finally {
            dispose(before)
        }
    }

    /**
     * 阶段一：重启前。把期望值写进 app 私有目录（instrumentation 进程用的是 app UID，
     * 重启后 CE 存储解锁仍可读），避免让 host 脚本去解析 instrumentation 的 STATUS 输出。
     * 脚本随后用 am start 让 app 脱离 force-stopped 状态，再执行 adb reboot。
     */
    @Test
    fun armBeforeReboot() {
        assumeTrue("仅由重启脚本的 arm 阶段调用", DeviceSupport.arguments.getString("stage") == "arm")
        val state = newSession(minutes = 5)
        val props = Properties().apply {
            setProperty("sessionId", state.id)
            setProperty("endWall", state.endWall.toString())
            setProperty("minutes", state.minutes.toString())
            setProperty("bootCount", currentBootCount().toString())
            setProperty("elapsedRealtime", SystemClock.elapsedRealtime().toString())
        }
        stateFile().outputStream().use { props.store(it, "nap device reboot verification") }
        DeviceSupport.report("sessionId", state.id)
        DeviceSupport.report("endWall", state.endWall.toString())
        DeviceSupport.report("minutes", state.minutes.toString())
        assertTrue("arm 阶段必须已经排上真系统闹钟", DeviceSupport.hasScheduledAlarm())
    }

    /** 阶段二：真重启后。校验单调时钟确实被重置、会话未丢、闹钟由开机广播重新排上。 */
    @Test
    fun verifyAfterReboot() {
        assumeTrue("仅由重启脚本的 verify 阶段调用", DeviceSupport.arguments.getString("stage") == "verify")
        assertTrue("找不到 arm 阶段写入的期望值文件", stateFile().exists())
        val props = Properties().also { stateFile().inputStream().use { s -> it.load(s) } }

        val sessionId = props.getProperty("sessionId").orEmpty()
        val minutes = props.getProperty("minutes")?.toIntOrNull() ?: 5
        val endWall = props.getProperty("endWall")?.toLongOrNull() ?: 0L
        val preBootCount = props.getProperty("bootCount")?.toIntOrNull() ?: -1
        val armedElapsed = props.getProperty("elapsedRealtime")?.toLongOrNull() ?: -1L
        assertTrue("arm 阶段必须记录会话 id", sessionId.isNotEmpty())

        val nowElapsed = SystemClock.elapsedRealtime()
        if (armedElapsed > 0L) {
            assertTrue(
                "elapsedRealtime 没有被重置，设备可能并没有真正重启（armed=$armedElapsed now=$nowElapsed）",
                nowElapsed < armedElapsed,
            )
        }

        val after = runBlocking { NapStore(context).current() }
        assertEquals("重启后会话 id 不得丢失（状态文件被清空是静默丢闹钟）", sessionId, after.id)
        assertEquals("重启后仍应是进行中会话", NapStatus.ACTIVE, after.status)
        assertFalse("状态文件不得被判为损坏", after.corrupted)
        assertTrue(
            "墙上时钟目标不得漂移（偏差 ${kotlin.math.abs(after.endWall - endWall)} ms）",
            kotlin.math.abs(after.endWall - endWall) < 1_000L,
        )

        val remaining = after.endElapsed - SystemClock.elapsedRealtime()
        assertTrue(
            "重启后的到点时刻必须按剩余时间重算（remaining=$remaining ms，minutes=$minutes）",
            remaining in 1L..minutes * 60_000L,
        )
        assertTrue(
            "真系统 AlarmManager 里必须有开机恢复重排的闹钟（dumpsys alarm 未找到 com.naptimer）",
            DeviceSupport.hasScheduledAlarm(),
        )

        val bootCount = currentBootCount()
        // 部分 ROM/模拟器不维护 BOOT_COUNT，重启后仍返回旧值或 -1；不能拿它当"是否真重启"
        // 的硬证据（uptime 回退才是）。这里只把观测值回报给脚本供人工判断。
        DeviceSupport.report("verifyBootCount", "$preBootCount->$bootCount")
        DeviceSupport.report("verifyBootCountChanged", (bootCount != preBootCount).toString())
        DeviceSupport.report("verifyRemainingMillis", remaining.toString())
        dispose(after)
        stateFile().delete()
    }

    private fun stateFile(): File = File(context.filesDir, "boot_verify.properties")

    private fun currentBootCount(): Int =
        try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (_: RuntimeException) {
            -1
        }
}
