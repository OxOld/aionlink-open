package org.aionlink.open

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation

@Composable
fun AuthExchangeDialog(onSubmit: (String) -> Unit, onDismiss: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    fun cancel() { pin = ""; onDismiss() }
    AlertDialog(
        onDismissRequest = ::cancel,
        title = { Text("Solicitud AUTH experimental") },
        text = { Column {
            Text("在车辆停放状态下，请再次输入当前代码。将发送一个试验性请求，检查响应，如果有效，将发送观察到的 AUTH 确认。接收器可能会出现故障或断开连接。目前尚无投影。")
            OutlinedTextField(value = pin, onValueChange = { pin = it.filter { c -> c in '0'..'9' }.take(6) },
                label = { Text("车辆代码") }, singleLine = true, modifier = Modifier.testTag("auth-exchange-pin"),
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
        } },
        confirmButton = { TextButton(enabled = pin.length == 6, modifier = Modifier.testTag("auth-exchange-send"), onClick = {
            val submitted = pin; pin = ""; onSubmit(submitted)
        }) { Text("Enviar solicitud experimental") } },
        dismissButton = { TextButton(onClick = ::cancel) { Text("取消") } }
    )
}
