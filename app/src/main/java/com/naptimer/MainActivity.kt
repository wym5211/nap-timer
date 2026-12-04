package com.naptimer

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateFormat
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Date
import kotlin.math.ceil
import kotlin.math.roundToInt

private val Rope = Color(0xFF927D5D)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableNapEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                NapScreen(this)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // 只放行本应用通知的回跳（naptimer://open/<id>）。MainActivity 因 LAUNCHER 必须
        // exported，第三方显式 Intent 不该借这个入口驱动会话状态机；普通冷启动的恢复
        // 已由 NapScreen 的 LaunchedEffect(Unit) 覆盖，这里跳过不会漏掉闹钟。
        if (intent.data?.scheme != "naptimer" || intent.data?.host != "open") return
        // singleTop 下点通知走 onNewIntent 而不是重建 Activity，LaunchedEffect(Unit) 不会重跑；
        // 进程存活期间丢失的闹钟要靠这里重新校验，否则界面会倒数一个不会响的闹钟。
        lifecycleScope.launch {
            val problem = NapAlarm.recoverSession(applicationContext) ?: return@launch
            Toast.makeText(this@MainActivity, problem.message, Toast.LENGTH_LONG).show()
            if (problem.openExactAlarmSettings) openExactAlarmSettings()
        }
    }
}

@Composable
private fun NapScreen(activity: MainActivity) {
    val store = remember { NapStore(activity.applicationContext) }
    val stored by store.state.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    var minutes by rememberSaveable { mutableIntStateOf(NapMath.DEFAULT_MINUTES) }
    var sound by rememberSaveable { mutableStateOf(true) }
    var soundId by rememberSaveable { mutableStateOf(SleepSound.CALM.id) }
    var initialized by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var showSoundSettings by remember { mutableStateOf(false) }
    var showFullScreenPermission by remember { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        Toast.makeText(
            activity,
            if (granted) "通知已开启，请再次点击开始午睡" else "请允许通知，否则可能无法看到闹钟提醒",
            Toast.LENGTH_LONG,
        ).show()
    }
    val load = stored
    val state = (load as? NapStateLoad.Loaded)?.state
    LaunchedEffect(Unit) {
        // 不做宽松预检：recoverSession 自己读严格状态，真 IDLE 返回 null，读故障返回 Problem。
        // 先用会降级成 IDLE 的读来跳过恢复，会让界面显示空闲而磁盘里仍有会话。
        val problem = NapAlarm.recoverSession(activity.applicationContext) ?: return@LaunchedEffect
        Toast.makeText(activity, problem.message, Toast.LENGTH_LONG).show()
        if (problem.openExactAlarmSettings) activity.openExactAlarmSettings()
    }
    LaunchedEffect(state) {
        if (state != null && !initialized) {
            minutes = state.minutes
            sound = state.sound
            soundId = state.soundId
            initialized = true
        }
    }

    fun beginNap(skipFullScreenPermission: Boolean = false) {
        if (busy || state == null) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        if (!NotificationManagerCompat.from(activity).areNotificationsEnabled()) {
            Toast.makeText(activity, "请开启通知，以便接收闹钟提醒", Toast.LENGTH_LONG).show()
            activity.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName),
            )
            return
        }
        if (!NapAlarm.canSchedule(activity)) {
            Toast.makeText(activity, "请允许设置精确闹钟，返回后再次点击开始", Toast.LENGTH_LONG).show()
            activity.openExactAlarmSettings()
            return
        }
        if (!skipFullScreenPermission && !NapAudioService.canUseFullScreenIntent(activity)) {
            showFullScreenPermission = true
            return
        }
        busy = true
        scope.launch {
            try {
                // 权限在预检之后被关掉时，start 会返回失败：这里补上设置入口。
                NapAlarm.start(activity.applicationContext, minutes, sound, soundId)?.let { problem ->
                    Toast.makeText(activity, problem.message, Toast.LENGTH_LONG).show()
                    if (problem.openExactAlarmSettings) activity.openExactAlarmSettings()
                }
            } catch (_: Exception) {
                Toast.makeText(activity, "设置失败，请重试", Toast.LENGTH_LONG).show()
            } finally {
                busy = false
            }
        }
    }

    fun stopNap(id: String) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                // 写盘失败不抛异常而是返回提示：会话仍在进行中，必须让用户看到并可以再点一次。
                NapAlarm.stop(activity.applicationContext, id)?.let { problem ->
                    Toast.makeText(activity, problem.message, Toast.LENGTH_LONG).show()
                }
            } catch (_: Exception) {
                Toast.makeText(activity, "停止失败，请重试", Toast.LENGTH_LONG).show()
            } finally {
                busy = false
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Background)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (load is NapStateLoad.Unavailable) {
            // 读失败时既不能显示空闲页（会诱导用户再开一个午睡），也不能显示倒计时：
            // 磁盘上的会话此刻不可知，只给出明确的恢复指引。
            Spacer(Modifier.height(100.dp))
            Text("午睡状态读取失败", fontSize = 22.sp, color = Ink, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(12.dp))
            Text("暂时无法确认是否有进行中的午睡，请重新打开应用", color = Green)
        } else if (state == null) {
            Spacer(Modifier.height(100.dp))
            Text("正在准备午睡...", color = Ink)
        } else if (state.status == NapStatus.RINGING) {
            Spacer(Modifier.height(100.dp))
            RingingContent(!busy && state.id.isNotEmpty()) { stopNap(state.id) }
        } else if (state.status == NapStatus.ACTIVE || state.status == NapStatus.PENDING) {
            Spacer(Modifier.height(45.dp))
            Text("安心休息", fontSize = 27.sp, color = Ink, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(12.dp))
            Text("正在为你守着时间", color = Green)
            Spacer(Modifier.height(80.dp))
            CountdownAndWakeTime(state.endElapsed)
            Spacer(Modifier.height(80.dp))
            Text(
                if (state.sound) "助眠声音 · ${SleepSound.fromId(state.soundId).label}" else "助眠声音 · 静音",
                color = Green,
            )
            Spacer(Modifier.height(28.dp))
            PrimaryButton("停止午睡", !busy) { stopNap(state.id) }
        } else {
            Column(Modifier.fillMaxWidth()) {
                Text("A LITTLE TIME FOR YOU", fontSize = 10.sp, letterSpacing = 2.sp, color = Green)
                Spacer(Modifier.height(12.dp))
                Text("午安，休息一下", fontSize = 27.sp, color = Ink, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(6.dp))
                Text("让接下来的时间慢一点。", color = Green, fontSize = 14.sp)
            }
            Spacer(Modifier.height(36.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text("$minutes", color = Ink, fontSize = 64.sp, lineHeight = 68.sp)
                Text("分钟", color = Ink, fontSize = 16.sp, modifier = Modifier.padding(start = 8.dp, bottom = 10.dp))
            }
            IdleWakeTime(minutes)
            Spacer(Modifier.height(12.dp))
            RopeSelector(minutes) { minutes = it }
            Text("上下拉动绳结，调整午睡时长", color = Green, fontSize = 12.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { minutes = NapMath.clampMinutes(minutes - 1) }) { Text("− 1 分钟", color = Green) }
                TextButton(onClick = { minutes = NapMath.clampMinutes(minutes + 1) }) { Text("+ 1 分钟", color = Green) }
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("助眠声音", modifier = Modifier.weight(1f), color = Ink)
                TextButton(onClick = { showSoundSettings = true }) {
                    Text(if (sound) "${SleepSound.fromId(soundId).label}  ›" else "静音  ›", color = Green)
                }
            }
            Spacer(Modifier.height(10.dp))
            PrimaryButton("开始午睡", !busy && initialized) { beginNap() }
        }
    }

    if (showSoundSettings) {
        SoundSettingsDialog(
            activity = activity,
            sound = sound,
            soundId = soundId,
            onSoundChange = { enabled, id ->
                sound = enabled
                soundId = id
            },
            onDismiss = { showSoundSettings = false },
        )
    }

    if (showFullScreenPermission) {
        AlertDialog(
            onDismissRequest = { showFullScreenPermission = false },
            title = { Text("允许全屏闹钟提醒") },
            text = { Text("开启后，到点时才能尝试自动点亮屏幕并显示闹钟。不开启仍可午睡，但可能无法自动亮屏。") },
            confirmButton = {
                TextButton(onClick = {
                    showFullScreenPermission = false
                    try {
                        activity.startActivity(
                            Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT)
                                .setData(Uri.parse("package:${activity.packageName}")),
                        )
                    } catch (_: RuntimeException) {
                        Toast.makeText(activity, "无法打开设置，请在系统设置中开启全屏提醒", Toast.LENGTH_LONG).show()
                    }
                }) { Text("前往设置") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showFullScreenPermission = false
                    beginNap(skipFullScreenPermission = true)
                }) { Text("仍然开始") }
            },
        )
    }
}

@Composable
private fun SoundSettingsDialog(
    activity: MainActivity,
    sound: Boolean,
    soundId: String,
    onSoundChange: (Boolean, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val player = remember {
        ExoPlayer.Builder(activity).build().apply {
            setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true,
            )
            repeatMode = Player.REPEAT_MODE_ONE
        }
    }
    var previewing by remember { mutableStateOf(false) }
    // 每次发起试听都换一个 token，让下面的 5 秒倒计时取消旧的、重新计时。
    var previewToken by remember { mutableIntStateOf(0) }
    DisposableEffect(player) {
        onDispose { player.release() }
    }

    /** 从头播放指定音频，并启动 5 秒自动停止。 */
    fun startPreview(option: SleepSound) {
        player.stop()
        player.setMediaItem(MediaItem.fromUri("android.resource://${activity.packageName}/${option.resId}"))
        player.prepare()
        player.play()
        previewing = true
        previewToken++
    }

    fun stopPreview() {
        player.pause()
        previewing = false
        previewToken++
    }

    // 切到后台时试听没有继续的意义：不暂停的话，它会在后台一直放到 5 秒倒计时结束。
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && previewing) stopPreview()
        }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }

    // 试听最多 5 秒；换曲目、手动停止或关闭弹窗时，key 变化会取消上一次 delay。
    LaunchedEffect(previewToken, previewing) {
        if (!previewing) return@LaunchedEffect
        delay(PREVIEW_DURATION_MS)
        player.pause()
        previewing = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("助眠声音") },
        text = {
            // 单层滚动。同向嵌套时内层到边前外层不动，页脚要先把曲目列表滚到底才露出来。
            Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                SleepSound.entries.forEach { option ->
                    SoundOptionRow(
                        label = option.label,
                        selected = sound && soundId == option.id,
                        onClick = {
                            onSoundChange(true, option.id)
                            startPreview(option)
                        },
                    )
                }
                SoundOptionRow(
                    label = "静音",
                    selected = !sound,
                    onClick = {
                        onSoundChange(false, soundId)
                        stopPreview()
                    },
                )
                if (sound) {
                    Text("点击任意一行即可选中并试听 5 秒", color = Green, fontSize = 12.sp)
                    Text("使用手机音量键调节音量", color = Green, fontSize = 12.sp)
                    TextButton(onClick = {
                        if (previewing) stopPreview() else startPreview(SleepSound.fromId(soundId))
                    }) { Text(if (previewing) "停止试听" else "重听 5 秒") }
                    SleepSound.fromId(soundId).attribution?.let { attribution ->
                        Text(
                            attribution,
                            color = Green,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } },
    )
}

/** 整行都是点击区域，避免只有文字宽度内可点。 */
@Composable
private fun SoundOptionRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .background(
                color = if (selected) Green.copy(alpha = 0.10f) else Color.Transparent,
                shape = RoundedCornerShape(8.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (selected) "✓" else "",
            modifier = Modifier.width(22.dp),
            color = Green,
            fontSize = 14.sp,
        )
        Text(label, color = if (selected) Green else Ink, fontSize = 14.sp)
    }
}

private const val PREVIEW_DURATION_MS = 5_000L

/**
 * 倒计时与预计唤醒时刻。计时状态只在这个叶子作用域内读取，1Hz tick 不会作废
 * NapScreen 整个 Column 内容 lambda（拉绳 Canvas、按钮都不再被每秒重组）。
 */
@Composable
private fun CountdownAndWakeTime(endElapsed: Long) {
    val context = LocalContext.current
    var nowElapsed by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var nowWall by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (isActive) {
            nowElapsed = SystemClock.elapsedRealtime()
            nowWall = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val remaining = NapMath.remainingMillis(endElapsed, nowElapsed)
    val seconds = ceil(remaining / 1000.0).toLong()
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            "%02d:%02d".format(seconds / 60, seconds % 60),
            fontSize = 64.sp,
            color = Ink,
        )
        Text("预计 ${timeText(context, nowWall + remaining)} 唤醒", color = Green)
    }
}

/**
 * 首页只显示到分钟，没必要每秒刷新；改时长时参数变化会立即重组。
 * 刷新对齐到整分：固定 60 秒会让采样时刻停在任意一秒，跨过整分后显示的唤醒分钟就是旧的。
 */
@Composable
private fun IdleWakeTime(minutes: Int) {
    val context = LocalContext.current
    var nowWall by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (isActive) {
            nowWall = System.currentTimeMillis()
            delay(60_000L - nowWall % 60_000L)
        }
    }
    Text("预计 ${timeText(context, nowWall + minutes * 60_000L)} 唤醒", color = Green, fontSize = 13.sp)
}

@Composable
private fun RopeSelector(minutes: Int, onChange: (Int) -> Unit) {
    val travel = 150.dp
    val travelPx = with(LocalDensity.current) { travel.toPx() }
    var draggedValue by remember { mutableFloatStateOf(minutes.toFloat()) }
    val currentMinutes by rememberUpdatedState(minutes)
    Box(
        modifier = Modifier
            .size(width = 120.dp, height = 206.dp)
            .semantics {
                contentDescription = "午睡时长"
                progressBarRangeInfo = ProgressBarRangeInfo(
                    minutes.toFloat(),
                    NapMath.MIN_MINUTES.toFloat()..NapMath.MAX_MINUTES.toFloat(),
                    NapMath.SPAN_MINUTES - 1,
                )
                setProgress {
                    onChange(NapMath.clampMinutes(it.roundToInt()))
                    true
                }
            },
        contentAlignment = Alignment.TopCenter,
    ) {
        Canvas(Modifier.size(width = 4.dp, height = 190.dp)) {
            drawLine(Rope, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), strokeWidth = 2.dp.toPx())
        }
        Box(
            modifier = Modifier
                .offset(y = travel * ((minutes - NapMath.MIN_MINUTES) / NapMath.SPAN_MINUTES.toFloat()))
                .size(48.dp)
                .pointerInput(travelPx) {
                    detectDragGestures(
                        onDragStart = { draggedValue = currentMinutes.toFloat() },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            draggedValue = (draggedValue + dragAmount.y / travelPx * NapMath.SPAN_MINUTES.toFloat())
                                .coerceIn(NapMath.MIN_MINUTES.toFloat(), NapMath.MAX_MINUTES.toFloat())
                            onChange(draggedValue.roundToInt())
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(width = 20.dp, height = 30.dp).background(Rope, CircleShape))
        }
    }
}

private fun MainActivity.openExactAlarmSettings() {
    if (Build.VERSION.SDK_INT >= 31) {
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                    .setData(Uri.parse("package:$packageName")),
            )
        } catch (_: RuntimeException) {
            Toast.makeText(this, "无法打开设置，请在系统设置中开启精确闹钟权限", Toast.LENGTH_LONG).show()
        }
    }
}

/**
 * 每次按系统当前设置取格式：java.text.DateFormat 只按 Locale 定模式、不跟随系统的 12/24 小时制，
 * 还会在构造时固化时区，进程常驻期间用户改了时区或语言它也不会变。
 */
private fun timeText(context: Context, millis: Long): String =
    DateFormat.getTimeFormat(context).format(Date(millis))
