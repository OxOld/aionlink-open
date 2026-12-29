package org.aionlink.open

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

enum class CodeReadiness { IDLE, PREPARING, READY, ANONYMIZED_EXPERIMENT, BLOCKED }
const val ANONYMIZED_EXPERIMENT_DETAIL = "Android 会隐藏本地地址。此测试为可选测试，其与 AION 的兼容性未经验证。"

/** Visible even when preflight is blocked. Entering a code never means it was transmitted. */
@Composable
fun ConnectionCodeDialog(readiness: CodeReadiness, detail: String, onSubmit: (String, Boolean, Boolean) -> Unit, onClose: () -> Unit) {
    var code by remember { mutableStateOf("") }
    var consent by remember { mutableStateOf(false) }
    var autoAuth by remember { mutableStateOf(false) }
    val experimental = readiness == CodeReadiness.ANONYMIZED_EXPERIMENT
    fun close() { code = ""; consent = false; autoAuth = false; onClose() }
    AlertDialog(onDismissRequest = ::close,
        title = { Text("关联我的 ICCOA") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(detail)
            Text("仅限您自己的已停放车辆。", style = MaterialTheme.typography.bodySmall)
            if (readiness == CodeReadiness.PREPARING) LinearProgressIndicator()
            if (experimental) {
                Text("将使用经过匿名处理的 Android 数据。该数据可能会被拒绝；它不会透露您的真实地址。")
                Row {
                    Checkbox(checked = consent, onCheckedChange = { consent = it }, modifier = Modifier.testTag("anonymous-consent"))
                    Text("我授权使用我的车辆进行此项测试")
                }
            }
            Row {
                Checkbox(checked = autoAuth, onCheckedChange = { autoAuth = it }, modifier = Modifier.testTag("auto-auth-consent"))
                Text("连接 Wi-Fi Direct 时，授权自动实验性身份验证（请求，如果响应有效，则确认）。代码暂时保存在内存中；可能会出现故障或断开连接。目前尚无投影。")
            }
            OutlinedTextField(value = code,
                onValueChange = { code = it.filter { c -> c in '0'..'9' }.take(6) },
                label = { Text("六位数密码") }, singleLine = true,
                modifier = Modifier.testTag("connection-code"),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                visualTransformation = PasswordVisualTransformation())
            Text(if (code.isEmpty()) "密钥不会被保存或导出。"
                else "密钥仅输入到内存中；尚未发送。")
            if (readiness == CodeReadiness.BLOCKED) Text("发送被阻止。输入密码无法解决未满足的要求。关闭将放弃操作。")
            Text("ICCOA 认证和投影仍有待实施。")
        } },
        confirmButton = { TextButton(enabled = (readiness == CodeReadiness.READY || experimental && consent) && code.length == 6,
            modifier = Modifier.testTag("submit-code"), onClick = {
                val submitted = code; val optedIn = experimental && consent; val automatic = autoAuth
                code = ""; consent = false; autoAuth = false; onSubmit(submitted, optedIn, automatic)
            }) { Text(if (experimental) "测试实验性连接" else "发送给我的接收端") } },
        dismissButton = { TextButton(onClick = ::close, modifier = Modifier.testTag("close-code")) { Text("关闭") } })
}
