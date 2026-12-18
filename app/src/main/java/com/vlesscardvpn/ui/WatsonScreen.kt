package com.vlesscardvpn.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.vlesscardvpn.core.*
import com.vlesscardvpn.watson.*
import kotlinx.coroutines.*

@Composable
fun WatsonEntry(onOpen:()->Unit) {
    OutlinedButton(onClick=onOpen,modifier=Modifier.fillMaxWidth()) {Text("ВАТСОН · приложения и приватность")}
}

@Composable
private fun WatsonCat() {
    val sprite=WatsonCatSprite.rows
    val palette=mapOf('K' to Color(0xFF203248),'F' to Color(0xFFF2A851),'L' to Color(0xFFFFD18D),
        'P' to Color(0xFFF49C9C),'E' to Color(0xFF397D73),'W' to Color(0xFFFFF4E0))
    Canvas(Modifier.size(80.dp,80.dp).semantics{contentDescription="ВАТСОН — пиксельный рыжий кот"}) {
        val unit=minOf(size.width/16,size.height/16)
        sprite.forEachIndexed {y,row->row.forEachIndexed {x,c->palette[c]?.let {drawRect(it,Offset(x*unit,y*unit),Size(unit,unit))}}}
    }
}

@Composable
fun WatsonScreen(openPhone:()->Unit) {
    val ctx=LocalContext.current
    val scope=rememberCoroutineScope()
    val settings by Store.settings.collectAsState()
    val evidence by AutoCheckEvidence.frame.collectAsState()
    val tunnel by Tunnel.status.collectAsState()
    val phoneStatus by PhoneBrain.status.collectAsState()
    val forecastValidation by PhoneBrain.validation.collectAsState()
    val automaticPower by PhonePower.state.collectAsState()
    val autoEnergyReason by AutoEnergyPolicy.reason.collectAsState()
    val autoDrain by AutoEnergyPolicy.drain.collectAsState()
    val tips by DeviceCoach.advice.collectAsState()
    val energyHistory by EnergyMeter.samples.collectAsState()
    val adaptiveSignal by AdaptiveProbeLoad.signal.collectAsState()
    LaunchedEffect(Unit) {withContext(Dispatchers.IO) {runCatching {DeviceCoach.sample(ctx)}}}
    val autoApps by WatsonMonitor.snapshot.collectAsState()
    val auditStatus by WatsonMonitor.status.collectAsState()
    var manualApps by remember {mutableStateOf<WatsonApps.Snapshot?>(null)}
    val apps = if (settings.automaticSecurityAudit) autoApps else manualApps
    LaunchedEffect(settings.automaticSecurityAudit) { manualApps = null }
    var scanning by remember {mutableStateOf(false)}
    var message by remember {mutableStateOf("")}
    var query by remember {mutableStateOf("")}
    var expanded by remember {mutableStateOf(setOf<String>())}
    var url by remember {mutableStateOf("")}
    var urlResult by remember {mutableStateOf<WatsonUrl.Result?>(null)}
    var confirm by remember {mutableStateOf(false)}
    var undo by remember {mutableStateOf<Pair<Boolean,Boolean>?>(null)}
    fun open(action:String,pkg:String?=null) {
        message=try {
            ctx.startActivity(Intent(action).apply{if(pkg!=null)data=Uri.parse("package:$pkg");addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)})
            "Открыты системные настройки. Изменения выполняете вы; после возвращения повторите аудит."
        } catch(_:Exception) {"Этот экран системных настроек недоступен."}
    }
    if(confirm) AlertDialog(onDismissRequest={confirm=false},title={Text("Убрать прямые RU-исключения?")},
        text={Text("Будут отключены только RU-список напрямую и весь RU-трафик напрямую. Это может изменить доступность сервисов. Текущий туннель автоматически не меняется: потребуется переподключение. Это не доказательство отсутствия утечек.")},
        confirmButton={TextButton(onClick={
            val old=Store.settings.value;undo=old.ruWhitelist to old.ruAllDirect
            Store.update{it.copy(settings=it.settings.copy(ruWhitelist=false,ruAllDirect=false))}
            confirm=false;message="Прямые RU-исключения выключены в настройках. Переподключите VPN для применения."
        }){Text("Отключить исключения")}},dismissButton={TextButton(onClick={confirm=false}){Text("Отмена")}})
    LazyColumn(Modifier.fillMaxSize().padding(horizontal=16.dp),verticalArrangement=Arrangement.spacedBy(12.dp),contentPadding=PaddingValues(vertical=16.dp)) {
        item {
            Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                Text("ВАТСОН · автоматическая экономия",style=MaterialTheme.typography.titleMedium)
                Text(automaticPower.reason,style=MaterialTheme.typography.bodyMedium)
                Text(autoEnergyReason,style=MaterialTheme.typography.bodyMedium)
                Text(forecastValidation,style=MaterialTheme.typography.bodySmall)
                Text("Ограничивается только необязательная работа приложения. Ток зарядки, температура и экономия заряда не гарантируются; VPN и явный поиск сохраняются.",style=MaterialTheme.typography.bodySmall)
            }
        }
        item {Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            WatsonCat()
            Column(Modifier.weight(1f)) {Text("ВАТСОН",style=MaterialTheme.typography.headlineMedium)
                Text("Ваш Аналитик Технологической Сохранности, Осторожности и Надёжности",style=MaterialTheme.typography.bodyMedium)
                Text("Локальный аудит · Experimental",style=MaterialTheme.typography.labelMedium)}
        }}
        item {Text("Не универсальный антивирус. Не читает сообщения и звонки, не доказывает отсутствие слежки. Нет облачной отправки, автоматической блокировки, удаления приложений или очистки чужой памяти.")}
        item {Text("Энергия и нагрев · только советы",style=MaterialTheme.typography.titleLarge)
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                Text("Локальное обучение по датчикам",Modifier.weight(1f))
                Switch(checked=settings.phoneLearning,onCheckedChange={on->Store.update{it.copy(settings=it.settings.copy(phoneLearning=on))}},
                    modifier=Modifier.semantics{contentDescription="ВАТСОН: локальное обучение по датчикам"})
            }
            Text(phoneStatus)
            Text("Подграф FlyWire учится на последующем нагреве и нехватке памяти этого телефона. Не измеряет вирусы или доказанную экономию батареи, не ограничивает проверки VPN и не закрывает приложения.")
            tips.forEach {Text(it.text)}
            EnergyChart(energyHistory,autoDrain)
        }
        item {OutlinedButton(onClick=openPhone,modifier=Modifier.fillMaxWidth()){Text("Оптимизатор и диагностика телефона")}}
        item {Text("Соединение и выбранные проверки",style=MaterialTheme.typography.titleLarge)
            Text("Состояние: "+ConnectionPresentationPolicy.heading(tunnel.state,tunnel.checkOk))
            Text("Выбрано: "+AutoChecks.label(AutoCheckProfile.of(settings.autoChecks)))
            val now=android.os.SystemClock.elapsedRealtime()
            val fresh=evidence?.takeIf{it.profile==AutoCheckProfile.of(settings.autoChecks) && it.limit==settings.autoLatencyMaxMs && now>=it.at && now-it.at<=90_000L}
            Text(if(settings.mode!=com.vlesscardvpn.model.Mode.AUTO) "Сервисный профиль относится к режиму Авто."
                else if(fresh==null) "Свежего результата текущего профиля нет. Неизвестность — не успешная проверка."
                else AutoAdmissionReason.describe(fresh.probe,fresh.profile,fresh.limit))
            Text("Это локальные пробы, не доказательство работы аккаунта, реального звонка или полного пути другого приложения через TUN.",style=MaterialTheme.typography.bodyMedium)
            adaptiveSignal?.let {sig ->
                Text("Адаптивный поиск: одновременных проб "+sig.slots+", доля неудач последней волны "+(sig.failureRatio*100).toInt()+"%, бюджет TCP-предфильтра "+sig.prefilterMs+" мс"+
                    (if(sig.keepTcpFailures) ", перегруженные волны не выкидывают TCP-промахи" else "")+
                    (if(sig.battery in 1..30 && !sig.charging) ", снижено из-за батареи ("+sig.battery+"%)" else ""),style=MaterialTheme.typography.bodyMedium)
            }
        }
        item {Text("Приватность VPN",style=MaterialTheme.typography.titleLarge)}
        items(WatsonPolicy.privacy(settings),key={"privacy:"+it.id}) {f->WatsonFact(f)}
        item {
            if(!settings.tunnelOnly && !settings.torAll && (settings.ruWhitelist || settings.ruAllDirect)) OutlinedButton(onClick={confirm=true},modifier=Modifier.fillMaxWidth()){Text("Отключить прямые RU-исключения…")}
            val previous=undo
            if(previous!=null && !settings.ruWhitelist && !settings.ruAllDirect) TextButton(onClick={
                Store.update{it.copy(settings=it.settings.copy(ruWhitelist=previous.first,ruAllDirect=previous.second))}
                undo=null;message="Прежние RU-исключения восстановлены в настройках. Для применения переподключите VPN."
            }){Text("Вернуть прежние RU-исключения")}
            OutlinedButton(onClick={open(AndroidSettings.ACTION_VPN_SETTINGS)},modifier=Modifier.fillMaxWidth()){Text("Системные настройки VPN")}
        }
        item {Text("Проверка ссылки · исследовательская модель",style=MaterialTheme.typography.titleLarge)
            Text("Две независимые исследовательские модели, включая readout подграфа FlyWire, обучены на историческом PhiUSIIL 2024 (Prasad & Chandra, UCI, CC BY 4.0). Не проверяет содержимое сайта и актуальные базы угроз. Поддерживается ограниченный набор ASCII HTTP(S)-ссылок; другие формы — неизвестность. Низкий результат не означает безопасность.",style=MaterialTheme.typography.bodyMedium)
            OutlinedTextField(value=url,onValueChange={url=it.take(8192);urlResult=null},label={Text("Вставьте ссылку без личных данных")},modifier=Modifier.fillMaxWidth(),singleLine=false,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri,autoCorrect=false))
            TextButton(onClick={urlResult=WatsonUrl.check(url)},enabled=url.isNotBlank()){Text("Проверить локально · не открывать")}
            urlResult?.let{r->
                Text(if(r.flyMeasured) "FlyWire: локальная оценка выполнена. Это не антивирусный вердикт." else "FlyWire: результат неизвестен; основная модель остаётся доступна.")
                Text(when {r.warning || r.flyWarning->"Исследовательское предупреждение: признаки похожи на фишинг. Не вводите пароль, проверьте источник независимым способом."
                !r.measured->"Не удалось оценить эту форму ссылки. Безопасность неизвестна."
                else->"Модель не выдала предупреждение. Безопасность всё равно неизвестна."},color=if(r.warning || r.flyWarning) Warn else MaterialTheme.colorScheme.onSurfaceVariant)}
            if(url.isNotEmpty()) TextButton(onClick={url="";urlResult=null}){Text("Очистить ссылку")}
        }
        item {Text("Приложения · манифест и разрешения",style=MaterialTheme.typography.titleLarge)
            Text("Только видимые Android приложения с иконкой запуска и VLESS Card. Скрытые, другие профили и часть системных приложений недоступны. Автоаудит читает только локальные метаданные, уступает поиску VPN и экономии ресурсов. Снимок хранится только в памяти, не отправляется. Нет постоянного сканирования каждую секунду. Это не сканирование кода на вирусы.")
            Row(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.SpaceBetween) {
                Text("Автоаудит разрешений", modifier=Modifier.weight(1f))
                Switch(settings.automaticSecurityAudit, { enabled -> Store.update { it.copy(settings=it.settings.copy(automaticSecurityAudit=enabled)) } })
            }
            Text(auditStatus, style=MaterialTheme.typography.bodyMedium)
            Button(onClick={scope.launch {
                scanning=true;message=""
                try {val manual=withContext(Dispatchers.IO){
                    if (Store.settings.value.automaticSecurityAudit) { WatsonMonitor.refresh(ctx, force=true); null }
                    else WatsonApps.scan(ctx)
                }; if (!Store.settings.value.automaticSecurityAudit) manualApps=manual
                    expanded=emptySet()}
                catch(e:CancellationException){throw e}
                catch(_:Exception){message="Аудит не завершён. Безопасность приложений неизвестна."}
                finally {scanning=false}
            }},enabled=!scanning,modifier=Modifier.fillMaxWidth()){Text(if(scanning) "Читаю разрешённые Android данные…" else "Проверить видимые приложения")}
            apps?.let{Text("Снимок: ${it.apps.size} приложений · "+java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it.at)))
                if(it.incomplete) Text("Снимок частичный: лимит 300 или некоторые пакеты недоступны.")}
            if(apps!=null) OutlinedTextField(query,{query=it.take(120)},label={Text("Найти в снимке")},modifier=Modifier.fillMaxWidth())
            if(message.isNotBlank()) Text(message,color=Warn)
        }
        items(apps?.apps.orEmpty().filter{query.isBlank() || it.label.contains(query,true) || it.packageName.contains(query,true)},key={"app:"+it.packageName}) {a->
            Card(Modifier.fillMaxWidth()) {Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                Text(a.label,style=MaterialTheme.typography.titleMedium);Text(a.packageName,style=MaterialTheme.typography.bodyMedium)
                TextButton(onClick={expanded=if(a.packageName in expanded) expanded-a.packageName else expanded+a.packageName}){Text(if(a.packageName in expanded) "Свернуть признаки" else "Показать признаки и ограничения")}
                if(a.packageName in expanded) {
                    WatsonPolicy.app(a).forEach{WatsonFact(it)}
                    OutlinedButton(onClick={open(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,a.packageName)}){Text("Разрешения в Android")}
                }
            }}
        }
    }
}
@Composable
private fun WatsonFact(f:WatsonFinding) {
    Column(verticalArrangement=Arrangement.spacedBy(3.dp)) {Text(f.title,style=MaterialTheme.typography.titleSmall);Text(f.detail,style=MaterialTheme.typography.bodyMedium)}
}

@Composable
private fun EnergyChart(history:List<com.vlesscardvpn.core.EnergyMeter.Sample>,drain:Double) {
    if(history.size<2) return
    Text("Батарея за последнее время",style=MaterialTheme.typography.titleSmall)
    Canvas(Modifier.fillMaxWidth().height(120.dp).semantics{contentDescription="График уровня батареи и температуры"}) {
        val firstAt=history.first().at
        val span=(history.last().at-firstAt).coerceAtLeast(1L).toFloat()
        fun x(at:Long)=(at-firstAt).toFloat()/span*size.width
        fun y(level:Int)=size.height*(1f-level.coerceIn(1,100)/100f)
        fun yTemp(t:Double)=size.height*(1f-((t-25.0).coerceIn(0.0,20.0)/20.0).toFloat())
        for(i in 1 until history.size) {
            val a=history[i-1]; val b=history[i]
            if(a.temp>0&&b.temp>0) drawLine(Color(0xFFE8710A),Offset(x(a.at),yTemp(a.temp)),Offset(x(b.at),yTemp(b.temp)),strokeWidth=3f)
        }
        for(i in 1 until history.size) {
            val a=history[i-1]; val b=history[i]
            drawLine(if(a.charging) Color(0xFF3E9B4F) else Color(0xFF2E7DDB),
                Offset(x(a.at),y(a.battery)),Offset(x(b.at),y(b.battery)),strokeWidth=5f)
        }
    }
    Text(if(drain>=0) "Синий — от батареи, зелёный — на зарядке, оранжевый — температура 25–45 °C. Расход вне зарядки: примерно "+"%.1f".format(java.util.Locale.ROOT,drain)+"%/ч. Хранится только в памяти устройства." else "Зелёный — на зарядке, синий — от батареи, оранжевый — температура 25–45 °C. Хранится только в памяти устройства.",style=MaterialTheme.typography.bodySmall)
}
