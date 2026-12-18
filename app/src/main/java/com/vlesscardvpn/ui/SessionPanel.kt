package com.vlesscardvpn.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.vlesscardvpn.core.Actions
import com.vlesscardvpn.core.SessionMeter

/** Only display samples measured by the service. No animation clock or polling here. */
@Composable
fun SessionPanel(meter: SessionMeter.Snapshot, minutes: Long, rx: Long, tx: Long) {
    val scheme = MaterialTheme.colorScheme
    val download = scheme.primary
    val upload = scheme.tertiary
    val samples = meter.history.takeLast(48)
    val peak = samples.maxOfOrNull { maxOf(it.down, it.up) } ?: 0L
    fun speed(bps: Long) = Actions.mbps((bps / 125).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())
    val elapsed = if (minutes < 60) "$minutes мин" else "${minutes / 60} ч ${minutes % 60} мин"
    Surface(Modifier.fillMaxWidth().padding(top = 12.dp), shape = RoundedCornerShape(22.dp), color = scheme.surface) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Сеанс", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(elapsed, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            }
            @Composable fun rate(title: String, value: Long, bytes: Long, tone: Color, modifier: Modifier) {
                Column(modifier) {
                    Text(title, style = MaterialTheme.typography.labelLarge, color = tone)
                    Text(if (samples.size < 2) "—" else speed(value),
                        style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.SemiBold)
                    Text(Actions.bytes(bytes), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (maxWidth < 278.dp || LocalDensity.current.fontScale > 1.2f) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        rate("↓ Загрузка", meter.down, rx, download, Modifier.fillMaxWidth())
                        rate("↑ Отдача", meter.up, tx, upload, Modifier.fillMaxWidth())
                    }
                } else Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    rate("↓ Загрузка", meter.down, rx, download, Modifier.weight(1f))
                    rate("↑ Отдача", meter.up, tx, upload, Modifier.weight(1f))
                }
            }
            if (samples.size < 2) {
                Text("Ждём первые замеры…", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            } else {
                val label = "Пик за ${samples.size} замеров · ${speed(peak)}"
                Canvas(Modifier.fillMaxWidth().height(80.dp).semantics { contentDescription = label }) {
                    val inset = 3.dp.toPx()
                    val floor = size.height - inset
                    val step = (size.width - 2 * inset) / (samples.size - 1)
                    for (i in 0..3) {
                        val y = inset + i * (floor - inset) / 3
                        drawLine(scheme.outlineVariant.copy(alpha = .5f), Offset(inset, y), Offset(size.width - inset, y))
                    }
                    fun plot(tone: Color, dashed: Boolean, get: (SessionMeter.Sample) -> Long) {
                        val path = Path()
                        samples.forEachIndexed { index, sample ->
                            val y = floor - (floor - inset) * (get(sample).toFloat() / peak.coerceAtLeast(1L))
                            if (index == 0) path.moveTo(inset, y) else path.lineTo(inset + index * step, y)
                        }
                        val dash = if (dashed) PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 5.dp.toPx())) else null
                        drawPath(path, tone, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round,
                            join = StrokeJoin.Round, pathEffect = dash))
                        if (!dashed) {
                            path.lineTo(size.width - inset, floor)
                            path.lineTo(inset, floor)
                            path.close()
                            drawPath(path, Brush.verticalGradient(listOf(tone.copy(alpha = .26f), Color.Transparent)))
                        }
                    }
                    plot(download, false) { it.down }
                    plot(upload, true) { it.up }
                }
                Text(label, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
            Text("По счётчикам приложения. Оператор может учитывать трафик иначе.",
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
    }
}
