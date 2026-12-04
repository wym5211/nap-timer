package com.naptimer

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

object NapAlarm {
    private val sessionMutex = Mutex()

    /** 开机广播的来源：升级安装不会重置 elapsedRealtime，和重启用的恢复时基不同。 */
    enum class BootReason { REBOOT, PACKAGE_UPDATED }

    /** 失败时返回可直接展示的提示；[openExactAlarmSettings] 为真时界面要引导用户去开权限。 */
    data class Problem(val message: String, val openExactAlarmSettings: Boolean = false)

    private const val NO_EXACT_ALARM_START = "请允许设置精确闹钟，返回后再次点击开始"
    private const val NO_EXACT_ALARM_RECOVER = "精确闹钟权限已关闭，请重新设置午睡"
    private const val STATE_UNSAVED_TEXT = "午睡状态未能保存，请重新打开应用"

    private fun pendingIntent(context: Context, id: String): PendingIntent {
        val intent = Intent(context, NapAlarmReceiver::class.java)
            .setData(Uri.parse("naptimer://alarm/$id"))
            .putExtra("id", id)
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun canSchedule(context: Context): Boolean {
        val manager = context.getSystemService(AlarmManager::class.java)
        return Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()
    }

    private fun schedule(context: Context, id: String, endElapsed: Long) {
        context.getSystemService(AlarmManager::class.java).setExactAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            endElapsed,
            pendingIntent(context, id),
        )
    }

    private fun cancel(context: Context, id: String) {
        if (id.isNotEmpty()) {
            context.getSystemService(AlarmManager::class.java).cancel(pendingIntent(context, id))
            pendingIntent(context, id).cancel()
        }
    }

    /** 返回 null 表示已成功开始，否则返回可直接展示的提示。 */
    suspend fun start(context: Context, minutes: Int, sound: Boolean, soundId: String): Problem? =
        withContext(NonCancellable) {
            sessionMutex.withLock { startLocked(context, minutes, sound, soundId) }
        }

    private suspend fun startLocked(
        context: Context,
        minutes: Int,
        sound: Boolean,
        soundId: String,
    ): Problem? {
        if (!canSchedule(context)) return Problem(NO_EXACT_ALARM_START, openExactAlarmSettings = true)
        val store = NapStore(context)
        val existing = try {
            store.current()
        } catch (_: IOException) {
            return Problem("无法读取午睡状态，请重试")
        }
        if (existing.status != NapStatus.IDLE) return Problem("已有进行中的午睡")
        val duration = NapMath.clampMinutes(minutes) * 60_000L
        val id = UUID.randomUUID().toString()
        val endElapsed = SystemClock.elapsedRealtime() + duration
        return try {
            // 先落 PENDING 再排系统闹钟：闹钟独立于本进程存活，进程若在两行之间被杀，
            // recoverSession 还能凭 PENDING 补排；反过来只会留下一个没人认领的闹钟。
            store.prepare(
                id = id,
                minutes = minutes,
                sound = sound,
                soundId = soundId,
                endElapsed = endElapsed,
                endWall = System.currentTimeMillis() + duration,
                bootCount = currentBootCount(context),
            )
            schedule(context, id, endElapsed)
            if (!store.activate(id)) {
                rollbackStart(context, store, id, Problem("午睡状态发生变化，请重试"))
            } else {
                resumeSession(
                    context, id, sound,
                    restoreAudio = true, silentText = "静音午睡中", prefix = "闹钟已设置，但",
                )
            }
        } catch (_: SecurityException) {
            rollbackStart(context, store, id, Problem(NO_EXACT_ALARM_START, openExactAlarmSettings = true))
        } catch (_: RuntimeException) {
            rollbackStart(context, store, id, Problem("设置闹钟失败，请重试"))
        } catch (_: IOException) {
            // DataStore 写盘失败抛的是 IOException，不属于 RuntimeException；
            // 此时闹钟可能已经排上，必须同样复位，不能让界面停留在假进行中。
            rollbackStart(context, store, id, Problem("设置闹钟失败，请重试"))
        }
    }

    private fun currentBootCount(context: Context): Int =
        try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (_: RuntimeException) {
            -1
        }

    /**
     * 结束会话并落盘。写盘瞬时失败常重试即愈，所以先重试一次。
     * 返回 true=已结束落盘；false=无匹配会话（旧 id 或已空闲），属正常空操作；
     * null=重试后仍写不进磁盘，调用方必须显式提示用户，不能把失败当成功继续清理。
     */
    private suspend fun finishSafely(store: NapStore, id: String): Boolean? =
        try {
            store.finish(id)
        } catch (_: IOException) {
            try {
                store.finish(id)
            } catch (_: IOException) {
                null
            }
        }

    /**
     * 开始流程的回滚：必须先确认结束标记已落盘，再决定是否取消闹钟。
     *
     * [finishSafely] 返回 null 时磁盘仍是 PENDING；若照常取消闹钟并只回一句"设置失败"，
     * 用户以为午睡不存在，重开应用却会按 PENDING 补排一个闹钟。此时保留闹钟与磁盘的
     * 一致状态，改为发一条持久提示，让 recoverSession 在下一次打开应用时收尾。
     */
    private suspend fun rollbackStart(context: Context, store: NapStore, id: String, failure: Problem): Problem {
        if (finishSafely(store, id) == null) {
            try {
                NapAudioService.notifyMissed(context, STATE_UNSAVED_TEXT, title = "午睡状态异常")
            } catch (_: RuntimeException) {
                // 提示投递失败不改变磁盘仍是 PENDING 的事实。
            }
            return Problem(STATE_UNSAVED_TEXT)
        }
        cancel(context, id)
        return failure
    }

    /**
     * 结束会话并落盘。返回 null 表示已结束，或本来就没有可停止的会话（旧 id / 已空闲）；
     * 否则是可直接展示的失败提示——此时会话仍在进行中，调用方不能把它当成已停止。
     */
    suspend fun stop(context: Context, id: String): Problem? = withContext(NonCancellable) {
        sessionMutex.withLock { stopLocked(context, id) }
    }

    private suspend fun stopLocked(context: Context, id: String): Problem? {
        val store = NapStore(context)
        return when (finishSafely(store, id)) {
            true -> {
                cleanupSession(context, id)
                null
            }
            null -> {
                // 停止标记写不进磁盘时会话仍是进行中：保留闹钟与磁盘状态一致
                // （取消闹钟会让下次恢复按 ACTIVE 重新排钟，用户明确停掉的午睡又会响）。
                // 但响铃通知与亮屏锁属于瞬时表现，必须收掉：否则锁屏上会一直挂着用户
                // 已按过停止的闹铃，兜底路径的 fallbackActive 又会抑制 onDestroy 的释放。
                cleanupTransient(context, id)
                val text = unsavedStopText(store)
                try {
                    NapAudioService.notifyMissed(context, text, title = "停止失败")
                } catch (_: RuntimeException) {
                    // 提示投递失败不改变会话仍在进行中的事实。
                }
                Problem(text)
            }
            // false：旧 id 或已空闲，没有可停止的会话，正常空操作，绝不能误报停止失败。
            false -> null
        }
    }

    /** 响铃中的会话闹钟已经响过，再说"仍会按时响铃"只会误导；读不到状态时按最坏情况提醒。 */
    private suspend fun unsavedStopText(store: NapStore): String {
        val ringing = try {
            store.current().status == NapStatus.RINGING
        } catch (_: IOException) {
            false
        }
        return if (ringing) "停止未能保存，请重试停止" else "停止未能保存，闹钟仍会按时响铃，请重试停止"
    }

    /** 只收瞬时表现（亮屏锁、通知、服务），不动已排的系统闹钟。 */
    private fun cleanupTransient(context: Context, id: String) {
        NapScreenWake.release()
        NapAudioService.cancelSessionNotification(context, id)
        NapAudioService.cancelAlarmNotifications(context)
        context.stopService(Intent(context, NapAudioService::class.java))
    }

    /** 会话结束后的统一收尾：用户主动停止与恢复失败都走这里，避免漏停音乐或漏清通知。 */
    private fun cleanupSession(context: Context, id: String) {
        cancel(context, id)
        cleanupTransient(context, id)
    }

    suspend fun ring(context: Context, id: String) = withContext(NonCancellable) {
        sessionMutex.withLock {
            val store = NapStore(context)
            var claimed = try {
                store.claimAlarm(id)
            } catch (_: IOException) {
                NapAudioService.cancelSessionNotification(context, id)
                context.stopService(Intent(context, NapAudioService::class.java))
                NapAudioService.notifyFailure(context, id, ringing = true)
                return@withLock
            }
            if (!claimed) {
                // 状态文件损坏会把会话连同 id 抹掉，claimAlarm 因对不上而返回 false。
                // 用损坏标记把它和"已取消的陈旧事件"区分开：重建会话后照常响铃，
                // 让通知、亮屏与关闭动作都复用正常链路，避免到点静默不响。
                claimed = try {
                    store.claimAfterCorruption(id)
                } catch (_: IOException) {
                    NapAudioService.notifyFailure(context, id, ringing = true)
                    return@withLock
                }
            }
            if (claimed) {
                // 必须趁广播的临时唤醒窗口还在就点亮屏幕：full-screen intent 有可能被
                // 系统降级成 heads-up，那时没有任何 Activity 会来补这一步。
                NapScreenWake.acquire(context)
                NapAudioService.cancelSessionNotification(context, id)
                // 清掉上一次响铃残留，让本次 full-screen intent 是新投递而不是更新。
                NapAudioService.cancelAlarmNotifications(context)
                try {
                    NapAudioService.start(context, id, ringing = true)
                } catch (_: RuntimeException) {
                    // startForegroundService 本身失败时，先停掉可能还在播放的助眠服务再发系统闹铃兜底。
                    context.stopService(Intent(context, NapAudioService::class.java))
                    NapAudioService.notifyFailure(context, id)
                }
            }
        }
    }

    /**
     * 重新打开应用时把进行中的午睡接回来。
     *
     * 覆盖 pending（开始流程被打断）和 active（进程被杀、升级安装等导致闹钟丢失）两种情况，
     * 两种状态都重新排一次闹钟，所以 active 会话不会再出现"界面在倒计时、闹钟已经没了"。
     */
    suspend fun recoverSession(context: Context): Problem? = withContext(NonCancellable) {
        sessionMutex.withLock {
            val store = NapStore(context)
            val state = try {
                store.current()
            } catch (_: IOException) {
                return@withLock Problem("无法读取午睡状态，请重试")
            }
            if (state.status != NapStatus.PENDING && state.status != NapStatus.ACTIVE) {
                // 损坏后的空偏好是 IDLE，但它不代表"确实没有午睡"，要给用户明确说明。
                return@withLock if (state.corrupted) {
                    Problem("上次的状态文件已损坏，请重新设置午睡")
                } else {
                    null
                }
            }
            val target = pendingTarget(state, SystemClock.elapsedRealtime(), currentBootCount(context))
            if (target == null) {
                // 到点后才恢复：按设计标记结束、清理通知与服务并提示，不补响。
                if (finishSafely(store, state.id) == null) return@withLock Problem("无法保存午睡状态，请重试")
                cleanupSession(context, state.id)
                return@withLock Problem("上次的午睡已到点，本次未能响铃")
            }
            restoreAlarm(
                context = context,
                store = store,
                state = state,
                targetElapsed = target,
                failedText = "无法恢复闹钟，请重新打开应用",
                restoreAudio = true,
                silentText = "静音午睡中",
                prefix = "闹钟已恢复，但",
            )
        }
    }

    /**
     * 恢复 pending 会话时该用的到点时刻。
     *
     * 同一次开机内（BOOT_COUNT 一致且余量未超出设定时长）endElapsed 仍然有效；
     * 若 BOOT_COUNT 已变化或剩余时间超出设定时长，说明它来自上一次开机（单调时钟已重置），
     * 此时改用墙上时钟估算剩余时长并换算成当前的单调时刻。
     *
     * BOOT_COUNT 读不到（部分 ROM 返回 -1）时退化为只靠 elapsedRealtime 的启发式：重启后
     * uptime 归零，旧 endElapsed 通常远大于 duration，仍会落到墙钟分支；只有"重启后已运行的
     * 时长超过写入时的 uptime"这一窄窗口会误判为同次开机，偏差为旧 uptime 量级。这里刻意
     * 不用墙上时钟反推是否重启：用户手动改系统时间会产生同样的偏差，按重启处理会让同次
     * 开机的倒计时跟着墙上时钟跳变，违反设计文档"修改系统时间不跳变"的约定。
     */
    private fun pendingTarget(state: NapState, nowElapsed: Long, currentBootCount: Int): Long? {
        val duration = state.minutes * 60_000L
        // -1 表示不可用，不能当成一次开机变化；交给下面的 elapsed 启发式兜底。
        val rebooted = state.bootCount >= 0 && currentBootCount >= 0 && state.bootCount != currentBootCount
        val remainingByElapsed = state.endElapsed - nowElapsed
        if (!rebooted && remainingByElapsed in 1L..duration) {
            return state.endElapsed
        }
        if (rebooted || remainingByElapsed > duration) {
            val remaining = NapMath.remainingMillis(state.endWall, System.currentTimeMillis())
                .coerceAtMost(duration)
            return if (remaining > 0) nowElapsed + remaining else null
        }
        return null
    }

    /**
     * 恢复进行中会话的唯一编排：权限检查 -> 排钟 -> 写回 -> 恢复音频/通知。
     *
     * 重开应用、开机、升级安装三个入口都走这里，只提供各自的到点时刻与音频模式。
     * 任何一步失败都统一结束会话、取消闹钟并留下提示，避免界面继续倒数一个没排上的闹钟。
     */
    private suspend fun restoreAlarm(
        context: Context,
        store: NapStore,
        state: NapState,
        targetElapsed: Long,
        failedText: String,
        restoreAudio: Boolean,
        silentText: String,
        prefix: String,
    ): Problem? {
        if (!canSchedule(context)) {
            finishAndNotify(context, store, state.id, NO_EXACT_ALARM_RECOVER)
            return Problem(NO_EXACT_ALARM_RECOVER, openExactAlarmSettings = true)
        }
        return try {
            schedule(context, state.id, targetElapsed)
            // endWall 必须和 endElapsed 一起写回：二次恢复还会读它，留着旧值会再次污染时基。
            val endWall = System.currentTimeMillis() +
                NapMath.remainingMillis(targetElapsed, SystemClock.elapsedRealtime())
            if (!store.recover(state.id, targetElapsed, endWall, currentBootCount(context))) {
                finishAndNotify(context, store, state.id, failedText)
                Problem("午睡状态发生变化，请重试")
            } else {
                // 闹钟已经排上，通知/音频失败按设计只提示、不回滚会话。
                resumeSession(context, state.id, state.sound, restoreAudio, silentText, prefix)
            }
        } catch (_: SecurityException) {
            finishAndNotify(context, store, state.id, failedText)
            Problem(NO_EXACT_ALARM_RECOVER, openExactAlarmSettings = true)
        } catch (_: RuntimeException) {
            finishAndNotify(context, store, state.id, failedText)
            Problem(failedText)
        } catch (_: IOException) {
            finishAndNotify(context, store, state.id, failedText)
            Problem(failedText)
        }
    }

    /** 让助眠音乐或静音提示跟上会话。返回 null 表示成功，否则返回可直接展示的提示。 */
    private suspend fun resumeSession(
        context: Context,
        id: String,
        sound: Boolean,
        restoreAudio: Boolean,
        silentText: String,
        prefix: String,
    ): Problem? =
        if (sound && restoreAudio) {
            try {
                NapAudioService.start(context, id, ringing = false)
                null
            } catch (_: RuntimeException) {
                Problem("${prefix}助眠音乐无法启动")
            }
        } else {
            try {
                NapAudioService.notifySession(context, id, silentText)
                null
            } catch (_: RuntimeException) {
                Problem("${prefix}无法显示午睡通知")
            }
        }

    private suspend fun finishAndNotify(context: Context, store: NapStore, id: String, text: String) {
        if (finishSafely(store, id) == null) {
            // 结束标记写不进磁盘：不做清理（磁盘状态仍是进行中，清理只会制造不一致），
            // 留下提示让用户重开应用，届时 recoverSession 会重试结束或恢复。
            try {
                NapAudioService.notifyMissed(context, STATE_UNSAVED_TEXT, title = "午睡状态异常")
            } catch (_: RuntimeException) {
            }
        } else {
            // true 已结束、false 会话已不在：都收尾并提示本次恢复失败。
            cleanupSession(context, id)
            try {
                NapAudioService.notifyMissed(context, text)
            } catch (_: RuntimeException) {
                // 提示失败不影响会话已结束的状态。
            }
        }
    }

    /**
     * 开机/升级恢复到点时刻。
     *
     * 重启会重置 elapsedRealtime，只能按墙上时钟估算剩余；升级安装不会重置单调时钟，
     * endElapsed 此刻仍然精确有效，用 endWall 覆写反而会让用户提前或延后被叫醒。
     */
    private fun bootTarget(context: Context, state: NapState, reason: BootReason): Long? {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (reason == BootReason.PACKAGE_UPDATED) {
            // endElapsed 明显超出时长或 bootCount 变化说明它来自上一次开机，此时退回墙上时钟。
            return pendingTarget(state, nowElapsed, currentBootCount(context))
        }
        val remaining = NapMath.remainingMillis(state.endWall, System.currentTimeMillis())
            .coerceAtMost(state.minutes * 60_000L)
        return if (remaining > 0) nowElapsed + remaining else null
    }

    /** 开机与升级共用的三句提示，只差在原因上：升级安装不会重启设备，对用户说"重启"是误导。 */
    private data class RecoveryTexts(val expired: String, val failed: String, val audioPaused: String)

    private fun recoveryTexts(reason: BootReason): RecoveryTexts =
        when (reason) {
            BootReason.REBOOT -> RecoveryTexts(
                expired = "设备重启期间已到点，本次未能响铃",
                failed = "重启后未能恢复闹钟，请重新设置",
                audioPaused = "设备重启后助眠音乐已暂停，闹钟仍在运行",
            )
            BootReason.PACKAGE_UPDATED -> RecoveryTexts(
                expired = "应用升级期间已到点，本次未能响铃",
                failed = "升级后未能恢复闹钟，请重新设置",
                audioPaused = "应用升级后助眠音乐已暂停，闹钟仍在运行",
            )
        }

    suspend fun recoverAfterBoot(context: Context, reason: BootReason): Unit = withContext(NonCancellable) {
        sessionMutex.withLock {
            val store = NapStore(context)
            val state = try {
                store.current()
            } catch (_: IOException) {
                // 开机广播没有界面也不消费返回值：读失败若不留下可见提示，重启清空
                // 全部闹钟后这次午睡就静默消失了，直接违反"闹钟不能静默失败"。
                try {
                    NapAudioService.notifyMissed(
                        context,
                        "无法读取午睡状态，请重新打开应用以恢复闹钟",
                        title = "午睡状态异常",
                    )
                } catch (_: RuntimeException) {
                    // 通知投递失败不改变会话仍在磁盘上的事实。
                }
                return@withLock
            }
            when (state.status) {
                NapStatus.ACTIVE, NapStatus.PENDING -> {
                    val target = bootTarget(context, state, reason)
                    val texts = recoveryTexts(reason)
                    if (target == null) {
                        finishAndNotify(context, store, state.id, texts.expired)
                    } else {
                        restoreAlarm(
                            context = context,
                            store = store,
                            state = state,
                            targetElapsed = target,
                            failedText = texts.failed,
                            restoreAudio = false,
                            silentText = if (state.sound) texts.audioPaused else "静音午睡中",
                            prefix = "闹钟已恢复，但",
                        )
                    }
                }
                // 响铃中的会话没有可恢复的上下文，按正常停止流程完整清理，
                // 否则通知、前台服务与唤醒锁会因为会话 id 已被清空而关不掉。
                NapStatus.RINGING -> stopLocked(context, state.id)
                NapStatus.IDLE -> if (state.corrupted) {
                    // 重启已清掉所有系统闹钟，会话又因文件损坏读不回来：不能静默丢掉。
                    try {
                        NapAudioService.notifyMissed(
                            context,
                            "状态文件损坏，上次的午睡未能恢复，请重新设置",
                            title = "午睡状态异常",
                        )
                    } catch (_: RuntimeException) {
                        // 通知投递失败不改变会话已丢失的事实。
                    }
                }
            }
            Unit
        }
    }
}

class NapAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra("id") ?: return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                NapAlarm.ring(context, id)
            } finally {
                pending.finish()
            }
        }
    }
}

/**
 * 开机和升级安装都会清掉已排的闹钟，但两者的恢复时基不同，见 [NapAlarm.BootReason]。
 *
 * exported=true 是接收隐式开机广播所必需的；而显式 Intent 按 component 投递会绕过
 * intent-filter 的 action 匹配，所以这里必须自己再校验一次 action。只放行系统的
 * protected-broadcast，第三方应用无法伪造这两个 action 来驱动会话状态机。
 */
class NapBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val reason = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> NapAlarm.BootReason.REBOOT
            Intent.ACTION_MY_PACKAGE_REPLACED -> NapAlarm.BootReason.PACKAGE_UPDATED
            else -> return
        }
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                NapAlarm.recoverAfterBoot(context, reason)
            } finally {
                pending.finish()
            }
        }
    }
}
