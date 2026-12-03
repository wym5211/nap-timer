package com.naptimer

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * 设备侧测试的唯一观测入口。
 *
 * 这里的每个量都来自真系统服务（PowerManager / KeyguardManager / NotificationManager /
 * dumpsys alarm），Robolectric 的 shadow 只能断言"代码调用了什么"，不能证明锁屏真的亮了、
 * 通知真的在锁屏可见、系统闹钟真的重新排上。测试进程不替被测代码伪造这些状态。
 */
object DeviceSupport {
    val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    val context: Context get() = instrumentation.targetContext
    val arguments get() = InstrumentationRegistry.getArguments()

    /** UiAutomation 提供的 shell 与 adb shell 同权限，用来读 dumpsys 和模拟电源键。 */
    fun shell(command: String): String {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
            BufferedReader(InputStreamReader(stream)).use { reader ->
                buildString {
                    while (true) appendLine(reader.readLine() ?: break)
                }
            }
        }
    }

    // instrumentation 进程运行在 target app 的 UID 上，只有 targetContext 的
    // NotificationManager 才能通过 NotificationManagerService.checkCallerIsSameApp。
    fun power(): PowerManager = context.getSystemService(PowerManager::class.java)
    fun keyguard(): KeyguardManager = context.getSystemService(KeyguardManager::class.java)
    fun notifications(): NotificationManager = context.getSystemService(NotificationManager::class.java)

    fun screenOn(): Boolean = power().isInteractive

    /** KEYCODE_POWER：真息屏/真唤醒，专测 ACQUIRE_CAUSES_WAKEUP 是否点亮屏幕。 */
    fun pressPower() {
        shell("input keyevent 26")
    }

    fun waitUntil(timeoutMs: Long = 8_000L, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            if (condition()) return true
            Thread.sleep(150L)
        } while (SystemClock.elapsedRealtime() < deadline)
        return condition()
    }

    /** 真系统 AlarmManager 的 dump：只有这里能证明重启后闹钟确实重新挂上了。 */
    fun scheduledAlarmLines(): List<String> =
        shell("dumpsys alarm").lineSequence().filter { it.contains("com.naptimer") }.toList()

    fun hasScheduledAlarm(): Boolean = scheduledAlarmLines().isNotEmpty()

    /** 把关键值回传给 host 侧脚本，脚本据此在重启前后做跨设备断言。 */
    fun report(key: String, value: String) {
        instrumentation.sendStatus(0, android.os.Bundle().apply { putString(key, value) })
    }
}
