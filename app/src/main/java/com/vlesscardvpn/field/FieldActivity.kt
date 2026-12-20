package com.vlesscardvpn.field

import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vlesscardvpn.BuildConfig
import com.vlesscardvpn.core.BoundedInput
import com.vlesscardvpn.ui.ConnectionDial
import kotlinx.coroutines.*

private val ice=Color(0xFF82DDFF)
private val mint=Color(0xFF70E8C4)
private val muted=Color(0xFFA8BBD0)
private val panel=Color(0xFF132536)
private val ink=Color(0xFF061523)

class FieldActivity:ComponentActivity() {
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme=darkColorScheme(primary=ice,onPrimary=ink,secondary=mint,background=ink,
                surface=panel,surfaceVariant=Color(0xFF20394C),onSurfaceVariant=muted)) { Screen() }
        }
    }

    @Composable private fun Screen() {
        val scope=rememberCoroutineScope()
        val state by FieldState.flow.collectAsState()
        val prefs=remember { getSharedPreferences("field",MODE_PRIVATE) }
        var telegram by remember { mutableStateOf(prefs.getBoolean("tg",false)) }
        var catalog by remember { mutableStateOf(FieldStore.catalog) }
        var busy by remember { mutableStateOf(true) }
        var message by remember { mutableStateOf("") }
        var confirm by remember { mutableStateOf(false) }
        val clipboard=LocalClipboardManager.current
        var copied by remember(state.reports,state.search!=null) { mutableStateOf(false) }
        fun start() {
            val request=Intent(this,FieldVpn::class.java).putExtra("telegram",telegram)
            if(Build.VERSION.SDK_INT>=26) startForegroundService(request) else startService(request)
        }
        val permission=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if(it.resultCode==RESULT_OK) start() else message="Android не разрешил VPN"
        }
        fun connect() {
            message=""
            val intent=VpnService.prepare(this)
            if(intent!=null) permission.launch(intent) else start()
        }
        fun load(thenConnect:Boolean, block:suspend () -> FieldCatalog?) {
            busy=true
            message="Проверяю список…"
            scope.launch {
                try {
                    val result=withContext(Dispatchers.IO) { block() }
                    if (BuildConfig.DEBUG) android.util.Log.i("FieldTest","catalog entries=${result?.entries?.size} exits=${result?.exits?.size}")
                    if(result?.ready==true) {
                        catalog=result
                        message=""
                        if(thenConnect) connect()
                    } else message=if(result==null) "" else "Нет подходящей пары RU и зарубежного выхода. Выберите другой список."
                } catch(e:CancellationException) { throw e }
                catch(e:Exception) {
                    if (BuildConfig.DEBUG) android.util.Log.i("FieldTest","import failure="+e.javaClass.simpleName)
                    message="Не удалось загрузить список. Попробуйте файл или другую сеть."
                }
                finally { busy=false }
            }
        }
        val file=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if(uri!=null && !state.running) load(false) {
                val data=checkNotNull(contentResolver.openInputStream(uri)).use { BoundedInput.read(it,16*1024*1024) }
                FieldStore.import(this,data.toString(Charsets.UTF_8))
            }
        }
        LaunchedEffect(Unit) {
            load(false) {
                if(BuildConfig.DEBUG && filesDir.resolve("fixture-field.txt").exists())
                    FieldStore.import(this@FieldActivity,filesDir.resolve("fixture-field.txt").readText())
                else FieldStore.load(this@FieldActivity)
            }
        }
        if(confirm) AlertDialog(onDismissRequest={confirm=false}, title={Text("Получить список с GitHub?")},
            text={Text("Для загрузки двух списков приложение обратится к GitHub напрямую до запуска VPN. Оператор увидит соединение. Публичные узлы принадлежат третьим лицам. Для автономной настройки выберите свой файл.")},
            confirmButton={ TextButton(onClick={confirm=false; load(true) { FieldStore.download(this@FieldActivity) }}) {Text("Загрузить и подключить")} },
            dismissButton={ TextButton(onClick={confirm=false}) {Text("Отмена")} })
        Column(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF0D2738),ink,ink)))
            .verticalScroll(rememberScrollState()).padding(horizontal=20.dp,vertical=18.dp),
            horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text("VLESS Card",fontSize=24.sp,fontWeight=FontWeight.Bold,color=Color.White,modifier=Modifier.weight(1f))
                Text("RU  /  2.0.8",color=ice,fontWeight=FontWeight.Medium,letterSpacing=1.sp)
            }
            Text("Телефон   →   Россия   →   Выход",color=muted,fontSize=15.sp)
            ConnectionDial(if(state.running) "Отключить" else "Подключить",state.live,busy || state.running && !state.live,
                state.live && !state.degraded,Modifier) {
                when {
                    state.running -> startService(Intent(this@FieldActivity,FieldVpn::class.java).setAction("stop"))
                    busy -> Unit
                    catalog==null -> confirm=true
                    else -> connect()
                }
            }
            Text(message.ifBlank { state.line },color=if(state.degraded) Color(0xFFFFC989) else if(state.live) mint else Color.White,fontWeight=FontWeight.SemiBold,
                textAlign=TextAlign.Center,fontSize=19.sp)
            if (state.live) Text("Резервы · ${state.backups}/3   ·   ${if(state.alternate) "Маска готова" else "Поиск маски"}",
                color=muted,textAlign=TextAlign.Center)
            if (state.notice.isNotEmpty()) Text(state.notice,color=Color(0xFFFFC989),textAlign=TextAlign.Center,fontSize=14.sp)
            if (state.rhythm.isNotEmpty()) Text(state.rhythm,color=ice,fontSize=14.sp,textAlign=TextAlign.Center)
            state.search?.let { progress ->
                Text(progress.text(),color=muted,fontSize=14.sp,textAlign=TextAlign.Center)
                if (progress.tg>=2) Text("Есть пары с рабочими HTTPS и DNS. Telegram не ответил. Его проверку можно отключить перед новым поиском.",
                    color=Color(0xFFFFC989),fontSize=14.sp,textAlign=TextAlign.Center)
                else if (progress.seconds>=20 && progress.failed>0) Text("Пока нет подходящей пары. После остановки поиска можно обновить список кнопкой «С GitHub».",
                    color=muted,fontSize=14.sp,textAlign=TextAlign.Center)
            }
            Surface(Modifier.fillMaxWidth(),color=panel,shape=RoundedCornerShape(22.dp)) {
                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    Text("Проверка сети",fontWeight=FontWeight.Bold,fontSize=18.sp)
                    for(link in Link.values()) {
                        val trial=state.reports[link]
                        if(link==Link.OTHER && trial==null) continue
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                            Text(link.label,Modifier.weight(1f),fontSize=15.sp,fontWeight=FontWeight.Medium)
                            Text(trial?.status ?: "Нет замеров",fontSize=13.sp,color=when {
                                trial==null -> muted
                                trial.complete && trial.summary.stable==true -> mint
                                trial.stopped || trial.complete -> Color(0xFFFFC989)
                                else -> ice
                            })
                        }
                        if(trial!=null) {
                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                                repeat(5) { i ->
                                    val color=when(trial.readings.getOrNull(i)?.ok) {
                                        true -> mint
                                        false -> Color(0xFFFF977F)
                                        null -> Color(0xFF31475B)
                                    }
                                    Box(Modifier.weight(1f).height(5.dp).background(color,RoundedCornerShape(4.dp)))
                                }
                            }
                            Text(trial.text().substringAfter('\n'),color=muted,fontSize=13.sp,lineHeight=19.sp)
                        }
                        HorizontalDivider(color=Color(0xFF263F51))
                    }
                    if(state.reports.isEmpty() && state.search==null) Text("После подключения пройдут пять проверок HTTPS и DNS. Смените сеть, чтобы сравнить результаты.",color=muted,fontSize=14.sp)
                    else OutlinedButton(onClick={
                        val summary=listOfNotNull(state.search?.text(),state.notice.takeIf { it.isNotBlank() },state.rhythm.takeIf { it.isNotBlank() }) +
                            state.reports.values.map { it.text() }
                        clipboard.setText(AnnotatedString("VLESS Card RU 2.0.8\n"+summary.joinToString("\n\n")))
                        copied=true
                    },modifier=Modifier.fillMaxWidth()) {Text(if(copied) "Скопировано" else "Скопировать без адресов")}
                }
            }
            if(!state.running) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Text("Требовать Telegram при старте",color=Color.White,modifier=Modifier.weight(1f))
                    Switch(checked=telegram,onCheckedChange={telegram=it;prefs.edit().putBoolean("tg",it).apply()},enabled=!busy)
                }
                Text("HTTPS и DNS проверяются всегда. Если Telegram не отвечает во время сеанса, VPN сохраняет рабочий маршрут.",
                    color=muted,fontSize=13.sp,lineHeight=18.sp)
                Text(catalog?.let { "Входы RU · ${it.entries.size}     Выходы · ${it.exits.size}" } ?: "При первом запуске нужен список серверов",
                    color=muted,fontSize=14.sp)
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick={file.launch(arrayOf("*/*"))},enabled=!busy,modifier=Modifier.weight(1f)) {Text("Из файла")}
                    OutlinedButton(onClick={confirm=true},enabled=!busy,modifier=Modifier.weight(1f)) {Text("С GitHub")}
                }
                Text("Ритм подбирает профиль по задержкам после подключения. При повторном поиске учитываются удачные маршруты за последние сутки.",
                    color=muted,fontSize=13.sp,lineHeight=18.sp)
                if(catalog!=null) TextButton(onClick={
                    FieldStore.forget(this@FieldActivity)
                    catalog=null
                    FieldState.flow.value=FieldState()
                    message=""
                },enabled=!busy) {Text("Очистить список и замеры")}
            }
            Text("Страна определяется по двум базам IP. Адреса входов видны сети. Успешная серия подтверждает доступность связи. Распознавание VPN она не проверяет.",color=muted,fontSize=13.sp,lineHeight=19.sp)
        }
    }
}
