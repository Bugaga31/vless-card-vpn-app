package com.vlesscardvpn.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.vlesscardvpn.core.RoutePrivacy
import com.vlesscardvpn.core.RuWhitelistPolicy
import com.vlesscardvpn.core.Tunnel
import com.vlesscardvpn.model.Settings

@Composable
fun RuWhitelistCard(settings: Settings, onStrict: (Boolean) -> Unit, onGeoChange: (Boolean) -> Unit, onChange: (Boolean) -> Unit) {
    val status by Tunnel.status.collectAsState()
    val scheme = MaterialTheme.colorScheme
    val enabled = !settings.tunnelOnly && !settings.torAll
    var showList by rememberSaveable { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = scheme.surface)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SwitchRow(settings.tunnelOnly, onStrict) {
                Icon(Icons.Default.Shield, null, tint = scheme.primary)
                Text("Строгий маршрут", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            Text("Без прямых RU-исключений. DNS через HTTPS внутри туннеля. Локальные адреса блокируются. Принтеры и некоторые банки могут стать недоступны.",
                style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            if (settings.tunnelOnly) Text("Для загрузки подписок, рейтингов и обновлений сначала подключитесь к сохранённому серверу. Если серверов нет, добавьте конфигурацию вручную.",
                style = MaterialTheme.typography.bodyMedium)
            if (status.state == Tunnel.State.CONNECTED && status.privacy != RoutePrivacy.from(settings)) {
                Text("Правила изменены. Переподключитесь на главной, чтобы применить их.", color = Warn)
            }
            HorizontalDivider()
            Text("Исключения", style = MaterialTheme.typography.titleSmall, color = scheme.primary)
            if (!enabled) Text("Сохранённые исключения приостановлены " +
                if (settings.tunnelOnly) "до отключения строгого маршрута." else "в режиме «Всё через Tor».",
                style = MaterialTheme.typography.bodyMedium)
            SwitchRow(enabled && settings.ruWhitelist, onChange, enabled = enabled) {
                Text("RU-сервисы напрямую", Modifier.weight(1f))
            }
            SwitchRow(enabled && settings.ruAllDirect, onGeoChange, enabled = enabled) {
                Text("RU-домены и IPv4 напрямую", Modifier.weight(1f))
            }
            Text("Прямые соединения и DNS этих доменов видны провайдеру. Расширенный список использует базу Karing, в ней возможны ошибки.",
                style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            TextButton(onClick = { showList = !showList }) {
                Text(if (showList) "Свернуть список" else "Какие сервисы входят")
                Icon(if (showList) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null)
            }
            if (showList) {
                Text(RuWhitelistPolicy.SERVICES.joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
                Text("База Karing · " + com.vlesscardvpn.core.KaringRuData.REVISION.take(8), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
