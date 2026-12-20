package com.vlesscardvpn.field

import com.vlesscardvpn.core.LinkStabilityPolicy
import kotlinx.coroutines.flow.MutableStateFlow

enum class Link(val label: String) {
    WIFI("Wi-Fi"), CELL("Мобильная сеть"), OTHER("Другая сеть");
    companion object {
        fun from(profile: String) = when {
            profile.startsWith("Wi-Fi") -> WIFI
            profile.startsWith("Моб.") -> CELL
            else -> OTHER
        }
    }
}

data class Reading(val ms: Int, val dns: Boolean, val telegram: Boolean?) {
    val ok get() = ms > 0 && dns && telegram != false
}

data class SearchStats(
    val link: Link, val seconds: Long=0, val warm: Boolean=false,
    val web: Int=0, val dns: Int=0, val tg: Int=0, val other: Int=0
) {
    val failed get() = web+dns+tg+other
    fun reject(p: Reading?) = when {
        p==null -> copy(other=other+1)
        p.ms==0 -> copy(web=web+1)
        !p.dns -> copy(dns=dns+1)
        p.telegram==false -> copy(tg=tg+1)
        else -> copy(other=other+1)
    }
    fun text() = buildString {
        append("${link.label} · поиск ${seconds} с · отклонено ${failed}")
        if (warm) append(" · из памяти")
        if (failed>0) {
            append("\nHTTPS ${web} · DNS ${dns} · TG ${tg} · таймауты и прочее ${other}")
        }
    }
}

data class Trial(val kind: Link, val mask: String, val exitCode: String, val firstMs: Long,
                 val readings: List<Reading>, val switches: Int, val stopped: Boolean = false,
                 val search: SearchStats? = null, val restored: Int = 0, val serviceMisses: Int = 0,
                 val moved: Int = 0) {
    val complete get() = readings.size == 5
    val summary get() = LinkStabilityPolicy.summarize(readings.map { LinkStabilityPolicy.Sample(it.ok,it.ms) },4500)
    val status get() = when {
        stopped && !complete -> "Серия прервана"
        !complete -> "Проверка · ${readings.size}/5"
        summary.stable == true -> "Серия пройдена"
        summary.answered < 5 -> "Были сбои"
        else -> "Большой разброс"
    }
    fun text(): String = buildString {
        appendLine("${kind.label} · $status")
        appendLine("RU → $exitCode · $mask · старт $firstMs мс")
        append("HTTPS ${readings.count { it.ms>0 }}/${readings.size} · DNS ${readings.count { it.dns }}/${readings.size}")
        if (readings.any { it.telegram!=null }) append(" · TG ${readings.count { it.telegram==true }}/${readings.size}")
        summary.medianMs?.let { append("\nМедиана HTTPS $it мс · разброс ${summary.spreadMs} мс") }
        search?.let { append("\nДо старта отклонено ${it.failed} · HTTPS ${it.web} · DNS ${it.dns} · TG ${it.tg} · прочее ${it.other}") }
        append("\nСмен маршрута · $switches · смен сети · $moved")
        if (restored>0 || serviceMisses>0) append("\nВосстановлений без разрыва · $restored · сбоев TG · $serviceMisses")
    }
}

data class FieldState(
    val running: Boolean = false, val live: Boolean = false, val line: String = "VPN выключен",
    val active: Link? = null, val backups: Int = 0, val alternate: Boolean = false,
    val reports: Map<Link,Trial> = emptyMap(), val attempt: Int = 0,
    val search: SearchStats? = null, val rhythm: String = "",
    val notice: String = "", val degraded: Boolean = false
) {
    fun interrupt() = copy(live=false,rhythm="",notice="",degraded=false,backups=0,alternate=false,active=null,
        reports=reports.mapValues { (_,t) -> if (t.complete) t else t.copy(stopped=true) })
    companion object { val flow = MutableStateFlow(FieldState()) }
}
