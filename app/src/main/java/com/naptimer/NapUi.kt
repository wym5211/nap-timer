package com.naptimer

import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val Background = Color(0xFFF7F5EB)
internal val Ink = Color(0xFF25382D)
internal val Green = Color(0xFF43634A)

internal fun ComponentActivity.enableNapEdgeToEdge() {
    // targetSdk 35 起系统强制边到边；更早的版本也统一开启，让背景延伸到状态栏和手势条。
    val barColor = Background.toArgb()
    enableEdgeToEdge(
        statusBarStyle = SystemBarStyle.light(barColor, barColor),
        navigationBarStyle = SystemBarStyle.light(barColor, barColor),
    )
}

@Composable
internal fun PrimaryButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Green),
    ) {
        Text(text, fontSize = 15.sp)
    }
}

@Composable
internal fun RingingContent(enabled: Boolean, onStop: () -> Unit) {
    Text("午睡结束", fontSize = 32.sp, color = Ink, fontWeight = FontWeight.Medium)
    Spacer(Modifier.height(14.dp))
    Text("休息好了，慢慢醒来", color = Green)
    Spacer(Modifier.height(50.dp))
    PrimaryButton("关闭闹钟", enabled, onStop)
}
