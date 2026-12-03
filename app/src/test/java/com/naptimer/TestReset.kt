package com.naptimer

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowNotificationManager

/**
 * Robolectric 4.14.1 的 ShadowNotificationManager 尚未暴露 setCanUseFullScreenIntent，
 * 在测试中显式提供可控开关，避免用被测方法自身分支导致另一半路径静默跳过。
 *
 * 同时记录每一次 notify 投递的 id（含随后被 cancel 的）：终态断言看不出"校验前就投递、
 * 随后又被取消"的顺序回归，只有投递历史能钉住"仅校验通过后投递"的契约。
 */
@Implements(NotificationManager::class)
class TestNotificationManagerShadow : ShadowNotificationManager() {
    companion object {
        @Volatile
        var canUseFullScreenIntentResult: Boolean = true

        val postedNotificationIds: MutableList<Int> = java.util.Collections.synchronizedList(mutableListOf())
    }

    @Implementation(minSdk = 34)
    protected fun canUseFullScreenIntent(): Boolean = canUseFullScreenIntentResult

    @Implementation
    protected override fun notify(tag: String?, id: Int, notification: Notification) {
        postedNotificationIds.add(id)
        super.notify(tag, id, notification)
    }
}

internal fun resetNapTestState(context: Context) {
    runBlocking {
        val store = NapStore(context)
        val state = store.current()
        if (state.id.isNotEmpty()) {
            NapAlarm.stop(context, state.id)
        }
    }
    NapScreenWake.release()
    NapAudioService.cancelAlarmNotifications(context)
    context.getSystemService(NotificationManager::class.java).cancelAll()
    TestNotificationManagerShadow.postedNotificationIds.clear()
    ShadowAlarmManager.setCanScheduleExactAlarms(true)
    TestNotificationManagerShadow.canUseFullScreenIntentResult = true
}

/** 等待独立投递的响铃通知出现并返回它；两个测试类共用，避免轮询节奏各自漂移。 */
internal suspend fun awaitAlarmAlert(manager: NotificationManager): Notification =
    withTimeout(5_000) {
        while (manager.activeNotifications.none { it.id == NapAudioService.ALARM_ALERT_ID }) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(10)
        }
        manager.activeNotifications.first { it.id == NapAudioService.ALARM_ALERT_ID }.notification
    }

/**
 * 清空进程级 DataStore 单例，使故障注入用例各自绑定到自己 Context 的文件。
 * preferencesDataStore 单例一旦建立就固定指向首个访问者的文件并内存缓存，跨用例会串味，
 * 所以每个故障用例开始前必须复位，让占文件/写失败落在本用例自己的文件上。
 */
internal fun resetNapDataStoreSingleton() {
    val delegateField = Class.forName("com.naptimer.NapStoreKt")
        .getDeclaredField("napDataStore\$delegate")
    delegateField.isAccessible = true
    val delegate = delegateField.get(null) ?: return
    for (field in delegate.javaClass.declaredFields) {
        if (androidx.datastore.core.DataStore::class.java.isAssignableFrom(field.type)) {
            field.isAccessible = true
            field.set(delegate, null)
        }
    }
}