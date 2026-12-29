package org.aionlink.open

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

/** The system owns the actual capture choice and asks for consent every session. */
@Composable
fun CaptureAppGuide(onContinue: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("分享应用程序") },
        text = { Text("在 Android 选择器中，选择一个应用程序，然后选择您想要显示的窗口。该应用程序的屏幕画面、声音和触摸功能尚未在车内进行验证。锁定手机时，图像可能会停止显示。如果您使用其他应用程序，请禁用 AionLink 的自动启动功能。") },
        confirmButton = { TextButton(onClick = onContinue, modifier = Modifier.testTag("capture-app-continue")) { Text("在安卓系统上选择") } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("capture-app-cancel")) { Text("取消") } }
    )
}
