package com.vlesscardvpn.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Route
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.vlesscardvpn.core.RoutePrivacy
import com.vlesscardvpn.core.Tunnel
import com.vlesscardvpn.model.Settings

@Composable
fun RouteSummary(status: Tunnel.Status, settings: Settings, tunActive: Boolean,
                 openSettings: () -> Unit, reconnect: () -> Unit) {
    val desired = remember(settings) { RoutePrivacy.from(settings) }
    val connected = status.state == Tunnel.State.CONNECTED
    val running = status.privacy.takeIf { connected && tunActive }
    val pending = running != null && running != desired
    val shown = running ?: desired
    val title = when {
        connected && running == null -> "Маршрут не подтверждён"
        shown.strict -> "Строгий маршрут"
        shown.geo -> "RU-домены и IP напрямую"
        shown.shortList -> "RU-сервисы напрямую"
        else -> "Без RU-исключений"
    }
    val detail = when {
        connected && running == null -> "Проверьте системный VPN"
        running == null -> if(shown.directRu) "Исключения включены" else "Правила подключения"
        shown.directRu -> "Часть DNS идёт напрямую"
        shown.autoDns -> "DNS через HTTPS в туннеле"
        else -> "DNS в туннеле по настройкам"
    }
    val tint = if (shown.directRu || pending || connected && running == null) Warn else MaterialTheme.colorScheme.primary
    Surface(onClick = openSettings, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
        color = tint.copy(alpha = .09f), contentColor = MaterialTheme.colorScheme.onSurface) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(if (shown.strict) Icons.Default.Shield else Icons.Default.Route, null, tint = tint)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.Default.ChevronRight, "Открыть настройки маршрута", tint = tint)
        }
    }
    if (pending) {
        Text("Сейчас действуют прежние правила", style = MaterialTheme.typography.bodyMedium, color = Warn)
        OutlinedButton(onClick = reconnect, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text("Применить и переподключить")
        }
    }
}
