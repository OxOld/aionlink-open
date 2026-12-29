package org.aionlink.open

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

@Composable
fun AuthProbeDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("检查车辆频道") },
        text = { Text("当您的车辆停放时，将打开一个短暂的 TCP 连接，连接到在三星和小米上观察到的 AUTH 通道。不会发送密钥或消息。结果既未确认身份验证，也未确认投影，接收方可能会关闭网络。") },
        confirmButton = { TextButton(onClick = onConfirm) { Text("检查我的车辆") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
