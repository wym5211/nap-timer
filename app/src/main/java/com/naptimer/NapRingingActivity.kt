package com.naptimer

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * 闹铃响起时覆盖锁屏的全屏界面。
 *
 * 只由 full-screen intent / 通知点击拉起，不参与首页返回栈。会话一旦不再是 RINGING
 * （用户点了关闭、通知里的关闭动作、或被别处取消），界面立即自行结束，避免停在锁屏上。
 */
class NapRingingActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableNapEdgeToEdge()
        super.onCreate(savedInstanceState)
        showOverLockScreen()
        // 锁在广播里已经获取，这里只续期；释放交给 NapAlarm.stop() / Service.onDestroy()，
        // 否则息屏再点亮会重建 Activity 时误把整次响铃的锁放掉。
        NapScreenWake.acquire(this)
        val id = intent.getStringExtra(NapAudioService.EXTRA_SESSION_ID).orEmpty()
        setContent {
            MaterialTheme {
                RingingScreen(
                    context = applicationContext,
                    intentId = id,
                    onFinished = { finish() },
                    // 结束标记没写进磁盘时页面要留下当重试入口，但不能继续强制常亮。
                    onUnsaved = { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) },
                )
            }
        }
    }

    private fun showOverLockScreen() {
        // 官方推荐用 FLAG_KEEP_SCREEN_ON 保持亮屏；setTurnScreenOn 只负责启动这一刻。
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            // 不要 requestDismissKeyguard：锁屏设有 PIN/图案/密码时，它会拉起系统的解锁界面，
            // 反而盖住「关闭闹钟」。setShowWhenLocked 本身就足以让这一页盖在锁屏上。
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
    }
}

@Composable
private fun RingingScreen(
    context: Context,
    intentId: String,
    onFinished: () -> Unit,
    onUnsaved: () -> Unit,
) {
    val store = remember { NapStore(context.applicationContext) }
    val load = store.state.collectAsState(initial = null).value
    val snapshot = (load as? NapStateLoad.Loaded)?.state
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    // 以磁盘上正在响铃的会话为准。清单未设 launchMode（standard）：FSI 与 CLEAR_TOP
    // 每次都拉起新实例，intentId 通常就是当前会话；磁盘优先只是防御 Intent 缺 extra
    // 或时序上携带过期 id，别误解为有实例复用需要处理 onNewIntent。
    val id = if (snapshot != null && snapshot.status == NapStatus.RINGING) snapshot.id else intentId

    // 返回键只会关掉这一页，闹铃照响，锁屏上就只剩通知；没有贪睡，离开这一页没有意义。
    BackHandler {}

    /** 没能确认会话已结束：页面留着让用户重试，同时放开常亮，交给系统正常的熄屏超时。 */
    fun stopUnconfirmed(message: String) {
        onUnsaved()
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    LaunchedEffect(load) {
        // 读失败时不能认定会话已结束：锁屏上的关闭入口必须保留到状态能确认为止。
        val current = (load as? NapStateLoad.Loaded)?.state
        if (current != null && current.status != NapStatus.RINGING) onFinished()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Background)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 24.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        RingingContent(!busy && id.isNotEmpty()) {
            busy = true
            scope.launch {
                try {
                    // 写盘失败不抛异常而是返回提示：会话还在进行中，这一页不能关。
                    val problem = NapAlarm.stop(context.applicationContext, id)
                    if (problem == null) onFinished() else stopUnconfirmed(problem.message)
                } catch (_: Exception) {
                    stopUnconfirmed("停止失败，请重试")
                } finally {
                    busy = false
                }
            }
        }
    }
}
