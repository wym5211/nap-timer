package com.naptimer

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * 文件损坏时的兜底标记。不能直接换成空偏好：那会把进行中的会话连同 id 一起抹掉，
 * 到点广播带着旧 id 来 claimAlarm 会对不上，整次午睡静默不响。留一个标记让
 * [NapStore.claimAfterCorruption] 能认出"这不是陈旧事件，而是状态丢失"。
 */
private val STATE_CORRUPTED = booleanPreferencesKey("state_corrupted")

private val Context.napDataStore by preferencesDataStore(
    name = "nap",
    corruptionHandler = ReplaceFileCorruptionHandler { preferencesOf(STATE_CORRUPTED to true) },
)

/**
 * 午睡会话的状态。
 *
 * 落盘时用小写名字，和 1.1 之前写入的字符串一模一样，升级安装不会把进行中的午睡变成空闲。
 */
enum class NapStatus {
    IDLE,
    PENDING,
    ACTIVE,
    RINGING;

    val storedName: String get() = name.lowercase()

    companion object {
        fun fromStored(value: String?): NapStatus = entries.firstOrNull { it.storedName == value } ?: IDLE
    }
}

data class NapState(
    val id: String = "",
    val status: NapStatus = NapStatus.IDLE,
    val minutes: Int = NapMath.DEFAULT_MINUTES,
    val sound: Boolean = true,
    val soundId: String = SleepSound.CALM.id,
    val endElapsed: Long = 0,
    val endWall: Long = 0,
    val bootCount: Int = -1,
    /** 状态文件损坏后被重建出来的空偏好，原会话已不可恢复。 */
    val corrupted: Boolean = false,
)

/**
 * 界面读取会话的结果。读失败必须和"确实空闲"分开表达：降级成 IDLE 会让界面显示
 * 没有午睡，而磁盘里可能仍有一个到点会响的会话，控制流也会因此跳过恢复。
 */
sealed interface NapStateLoad {
    data class Loaded(val state: NapState) : NapStateLoad
    data object Unavailable : NapStateLoad
}

private const val STATE_RETRY_MILLIS = 2_000L

class NapStore(private val context: Context) {
    companion object {
        /**
         * 仅测试可见：让 [finish] 在真正落盘前消耗一次瞬时 IOException，用于覆盖
         * NapAlarm.finishSafely 的「首次失败后重试成功」与「两次都失败」两条分支。
         *
         * 生产构建恒为 0。这里注入的是磁盘写失败本身，重试仍走真实 DataStore 写入，
         * 状态机与收尾逻辑都不被测试替身替换，避免测试变绿而生产变红。
         */
        internal val transientFinishFailures = AtomicInteger(0)
    }

    private object Keys {
        val id = stringPreferencesKey("id")
        val status = stringPreferencesKey("status")
        val minutes = intPreferencesKey("minutes")
        val sound = booleanPreferencesKey("sound")
        val soundId = stringPreferencesKey("sound_id")
        val endElapsed = longPreferencesKey("end_elapsed")
        val endWall = longPreferencesKey("end_wall")
        val bootCount = intPreferencesKey("boot_count")
    }

    /**
     * 界面展示用：读失败发射 [NapStateLoad.Unavailable]，稍后重订阅上游。
     * 旧的 catch + emit 只发一次就结束 Flow，界面会永久冻结在降级值上，磁盘恢复也不刷新。
     */
    val state: Flow<NapStateLoad> = context.napDataStore.data
        .map<Preferences, NapStateLoad> { prefs -> NapStateLoad.Loaded(prefs.toNapState()) }
        .retryWhen { cause, _ ->
            if (cause is IOException) {
                emit(NapStateLoad.Unavailable)
                delay(STATE_RETRY_MILLIS)
                true
            } else {
                false
            }
        }

    private fun Preferences.toNapState(): NapState = NapState(
        id = this[Keys.id] ?: "",
        status = NapStatus.fromStored(this[Keys.status]),
        minutes = NapMath.clampMinutes(this[Keys.minutes] ?: NapMath.DEFAULT_MINUTES),
        sound = this[Keys.sound] ?: true,
        soundId = SleepSound.fromId(this[Keys.soundId]).id,
        endElapsed = this[Keys.endElapsed] ?: 0,
        endWall = this[Keys.endWall] ?: 0,
        bootCount = this[Keys.bootCount] ?: -1,
        corrupted = this[STATE_CORRUPTED] ?: false,
    )

    /**
     * 控制流与快照读取的唯一入口：读失败必须抛 IOException，交给调用方的错误分支。
     * 不再提供"读不到就当空闲"的宽松读，避免界面降级语义渗进状态机。
     */
    suspend fun current(): NapState = context.napDataStore.data.first().toNapState()

    suspend fun prepare(
        id: String,
        minutes: Int,
        sound: Boolean,
        soundId: String,
        endElapsed: Long,
        endWall: Long,
        bootCount: Int = -1,
    ) {
        context.napDataStore.edit { prefs ->
            // 开始新会话即消费损坏标记，避免旧闹钟到点时把这次新会话误当成损坏重建。
            prefs.remove(STATE_CORRUPTED)
            prefs[Keys.id] = id
            prefs[Keys.status] = NapStatus.PENDING.storedName
            prefs[Keys.minutes] = NapMath.clampMinutes(minutes)
            prefs[Keys.sound] = sound
            prefs[Keys.soundId] = SleepSound.fromId(soundId).id
            prefs[Keys.endElapsed] = endElapsed
            prefs[Keys.endWall] = endWall
            prefs[Keys.bootCount] = bootCount
        }
    }

    suspend fun activate(id: String): Boolean {
        var changed = false
        context.napDataStore.edit { prefs ->
            if (prefs[Keys.id] == id && NapStatus.fromStored(prefs[Keys.status]) == NapStatus.PENDING) {
                prefs[Keys.status] = NapStatus.ACTIVE.storedName
                changed = true
            }
        }
        return changed
    }

    suspend fun claimAlarm(id: String): Boolean {
        var claimed = false
        context.napDataStore.edit { prefs ->
            val currentId = prefs[Keys.id] ?: ""
            val status = NapStatus.fromStored(prefs[Keys.status])
            if (currentId.isNotEmpty() && currentId == id &&
                (status == NapStatus.ACTIVE || status == NapStatus.PENDING)
            ) {
                prefs[Keys.status] = NapStatus.RINGING.storedName
                claimed = true
            }
        }
        return claimed
    }

    /**
     * 状态文件损坏后 DataStore 会用带损坏标记的空偏好替换它，原会话 id 丢失。
     * 到点广播仍带着原 id，这里重建一个 RINGING 会话，让闹铃、通知与"关闭闹钟"
     * 都走正常链路；非损坏场景返回 false，陈旧事件照旧被忽略，不会被误唤醒。
     */
    suspend fun claimAfterCorruption(id: String): Boolean {
        if (id.isEmpty()) return false
        var claimed = false
        context.napDataStore.edit { prefs ->
            if (prefs[STATE_CORRUPTED] == true) {
                prefs[Keys.id] = id
                prefs[Keys.status] = NapStatus.RINGING.storedName
                prefs.remove(STATE_CORRUPTED)
                claimed = true
            }
        }
        return claimed
    }

    suspend fun finish(id: String): Boolean {
        val fail = synchronized(transientFinishFailures) {
            if (transientFinishFailures.get() > 0) {
                transientFinishFailures.decrementAndGet()
                true
            } else {
                false
            }
        }
        if (fail) throw IOException("injected transient finish write failure")
        var changed = false
        context.napDataStore.edit { prefs ->
            val currentId = prefs[Keys.id] ?: ""
            if (currentId.isNotEmpty() && currentId == id) {
                prefs[Keys.status] = NapStatus.IDLE.storedName
                prefs[Keys.id] = ""
                changed = true
            }
        }
        return changed
    }

    /** 恢复时到点时刻按单调时钟重算，墙上时钟目标必须一起写回，否则二次恢复会读到旧值。 */
    suspend fun recover(id: String, endElapsed: Long, endWall: Long, bootCount: Int = -1): Boolean {
        var changed = false
        context.napDataStore.edit { prefs ->
            val status = NapStatus.fromStored(prefs[Keys.status])
            if (prefs[Keys.id] == id && (status == NapStatus.ACTIVE || status == NapStatus.PENDING)) {
                prefs[Keys.endElapsed] = endElapsed
                prefs[Keys.endWall] = endWall
                prefs[Keys.bootCount] = bootCount
                prefs[Keys.status] = NapStatus.ACTIVE.storedName
                changed = true
            }
        }
        return changed
    }
}
