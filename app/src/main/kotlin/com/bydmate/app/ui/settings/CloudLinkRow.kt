package com.bydmate.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.bydmate.app.data.autoservice.CloudOverWifiManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun CloudLinkRow(manager: CloudOverWifiManager, adbReady: Boolean) {
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    SettingActionRow(
        title = "Связь с облаком BYD",
        description = "С OpenWiFi можно оставить переключатель выше выключенным. Проверка не меняет настройки машины.",
        buttonLabel = if (checking) "Проверяю…" else "Проверить",
        enabled = !checking,
        onClick = {
            checking = true
            scope.launch {
                try {
                    val link = withTimeoutOrNull(8_000L) { withContext(Dispatchers.IO) { manager.checkLink(adbReady) } }
                    result = link?.summary() ?: "Проверка заняла больше 8 секунд. Повтори попытку."
                } catch (e: CancellationException) {
                    throw e
                } catch (_: java.io.IOException) {
                    result = "Не удалось прочитать состояние связи."
                } finally {
                    checking = false
                }
            }
        },
    )
    if (result.isNotEmpty()) SettingHint(text = result)
}

private fun CloudOverWifiManager.LinkCheck.summary(): String {
    val format = SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault())
    val wifi = if (wifiValidated) "подтверждён" else "не подтверждён"
    val cloud = when {
        !adbAvailable -> "нет доступа по ADB"
        tcp == true -> "есть соединение"
        tcp == false -> "нет соединения"
        else -> "нет данных"
    }
    val last = if (lastConnectedMs > 0) format.format(Date(lastConnectedMs)) else "нет данных"
    return "Проверка ${format.format(Date(checkedMs))} · Интернет по Wi-Fi $wifi. Облако BYD (TCP) — $cloud. " +
        "Последнее подтверждение TCP — $last. Связь во время сна не проверяется."
}
