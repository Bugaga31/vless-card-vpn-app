package com.vlesscardvpn.ui

import android.content.Intent
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import kotlinx.coroutines.launch
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.platform.LocalLifecycleOwner
import com.vlesscardvpn.core.Actions
import com.vlesscardvpn.core.Apps
import com.vlesscardvpn.core.ByeDpiArgs
import com.vlesscardvpn.core.DpiStrategies
import com.vlesscardvpn.core.Net
import com.vlesscardvpn.core.Store
import com.vlesscardvpn.core.Tester
import com.vlesscardvpn.core.XrayCore
import com.vlesscardvpn.model.Balance
import com.vlesscardvpn.model.Settings

@Composable
fun SettingsScreen(openAssistant: () -> Unit = {}) {
    val s by Store.settings.collectAsState()
    val busy by Actions.running.collectAsState()
    val ctx = LocalContext.current
    fun set(f: (Settings) -> Settings) = Store.update { it.copy(settings = f(it.settings)) }
    var wipeDialog by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Настройки", fontSize = 30.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 8.dp))
        val storageError by Store.storageError.collectAsState()
        if (storageError.isNotEmpty()) Text(storageError, color = Bad, fontSize = 13.sp)
        RuWhitelistCard(s, onStrict = { enabled -> set { it.copy(tunnelOnly = enabled) } },
            onGeoChange = { enabled -> set { it.copy(ruAllDirect = enabled) } }) { enabled -> set { it.copy(ruWhitelist = enabled) } }
        Group("Доступность сайтов") {
            val wl by com.vlesscardvpn.core.Whitelist.last.collectAsState()
            val sc = rememberCoroutineScope(); var checking by remember { mutableStateOf(false) }
            Hint(wl?.let { com.vlesscardvpn.core.Whitelist.report(it) } ?: "Проверяет доступ к трём группам сайтов через подключённый маршрут. Ограничения самого оператора эта проверка не определяет.")
            Button(onClick = { checking = true; sc.launch { com.vlesscardvpn.core.Whitelist.check(); checking = false } }, enabled = !checking, modifier = Modifier.fillMaxWidth()) {
                Text(if (checking) "Проверяю…" else "Проверить сеть")
            }
        }
        TextButton(onClick=openAssistant) { Text("Открыть помощника") }
        Group("Автоматический выбор") { AutoCheckSettings(); HorizontalDivider(); AutoLatencySettings() }
        Group("Проверка через VLESS") {
            val report by com.vlesscardvpn.core.Actions.netReport.collectAsState()
            Hint(report.verdict.ifEmpty { "Проверки YouTube, Telegram, WhatsApp, Discord и UDP для звонков идут только через подключённый VLESS-сервер." })
            if (report.details.isNotEmpty()) Text(report.details, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = { com.vlesscardvpn.core.Actions.diagnoseNetwork() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text("Проверить маршрут и звонки")
            }
        }
        Group("Видимость для провайдера") {
            Hint("Провайдер видит IP первого узла, время и объём данных. Даже строгий маршрут не скрывает страну этого IP и не меняет тариф. Установка связи, поиск серверов и часть служебных запросов могут идти вне VPN. При обрыве используйте системную блокировку соединений без VPN.")
            if(!s.tunnelOnly && !s.torAll && (s.ruWhitelist || s.ruAllDirect)) Hint("RU-исключения включены: соответствующие прямые соединения и обычные DNS видны провайдеру. Расширение RU-списка — не маскировка зарубежного трафика.")
        }
        Group("Защита данных") {
            Hint(if (com.vlesscardvpn.BuildConfig.DEBUG) "Отладочная сборка: state.json не зашифрован для тестов. Для повседневного использования установите подписанный релиз."
                else "Локальные серверы, подписки и настройки шифруются AES-256-GCM; ключ хранится в Android Keystore. Токен личного GitHub-облака тоже зашифрован. При утрате ключа потребуется ваша переносимая резервная копия.")
        }
        Group("Общее облако") {
            val rctx = androidx.compose.ui.platform.LocalContext.current
            var ron by remember { mutableStateOf(com.vlesscardvpn.core.Report.enabled(rctx)) }
            Toggle("Публичные подсказки Xray", "Проверенные облаком конфигурации, свежие замеры скорости и ограниченные рецепты обхода. Облачные кандидаты ранжируются во всём каталоге и получают места в ограниченных волнах проверки, но доступность и скорость подтверждает телефон. Это не личный GitHub-backup и не гарантия скорости у вашего оператора.", ron) {
                ron = it; com.vlesscardvpn.core.Report.setEnabled(rctx, it)
            }
            var bon by remember { mutableStateOf(com.vlesscardvpn.core.Report.bugsEnabled(rctx)) }
            Toggle("Отчёты о сбоях", "Крахи приложения и неудачные подключения уходят в общее облако анонимно: без сайтов, адресов и длинных чисел. Так ошибки видно раньше и чинятся они быстрее. Не чаще раза в 20 минут и не больше четырёх в день.", bon) {
                bon = it; com.vlesscardvpn.core.Report.setBugsEnabled(rctx, it)
            }
            val bugStatus = com.vlesscardvpn.core.Report.bugStatus(rctx)
            if (bugStatus.isNotBlank()) Text(bugStatus, fontSize = 12.sp)
            val publicStatus by com.vlesscardvpn.core.CloudSpeed.status.collectAsState()
            Text(publicStatus, fontSize = 12.sp)
            OutlinedButton(onClick = { com.vlesscardvpn.core.Actions.refreshPublicCloud() }, enabled = ron) { Text("Обновить публичные подсказки") }
            OutlinedButton(onClick = { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/Bugaga31/vless-card-vpn-app/blob/servers/devices.md"))) } }) { Text("Сводка устройств в облаке") }
            if (!com.vlesscardvpn.core.Report.available()) Text("В этой сборке отправка отчётов отключена — только приём общего облака.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            com.vlesscardvpn.core.Report.lastText(rctx).takeIf { it.isNotEmpty() }?.let { Text(it, fontSize = 12.sp) }
        }
        Group("Облако (ваш GitHub)") {
            val cctx = androidx.compose.ui.platform.LocalContext.current
            val cs by com.vlesscardvpn.core.CloudSync.state.collectAsState()
            var repo by remember { mutableStateOf(com.vlesscardvpn.core.CloudSync.repo(cctx)) }
            var token by remember { mutableStateOf("") }
            var on by remember { mutableStateOf(com.vlesscardvpn.core.CloudSync.configured(cctx)) }
            Text("Маски, обход DPI, результаты серверов и мини-нейросеть сохраняются в ваш закрытый репозиторий GitHub (раз в 3 часа, если что-то изменилось) и возвращаются на новом телефоне или после переустановки — заново учить маски не надо. " +
                "Нужен токен GitHub (Fine-grained, доступ только к этому репозиторию, Contents: Read and write). На телефоне токен шифруется ключом Android Keystore. Копия в GitHub переносимая, но не зашифрованная: в ней могут быть ключи серверов и ссылки подписок. Используйте только закрытый репозиторий.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            androidx.compose.material3.OutlinedTextField(repo, { repo = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), label = { Text("Репозиторий (имя/репо)") })
            androidx.compose.material3.OutlinedTextField(token, { token = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), label = { Text(if (on) "Токен сохранён (ввести новый)" else "Токен GitHub") })
            if (cs.text.isNotEmpty()) Text(cs.text, fontSize = 13.sp)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val err = com.vlesscardvpn.core.CloudSync.save(cctx, repo, token)
                    if (err != null) com.vlesscardvpn.core.CloudSync.state.value = com.vlesscardvpn.core.CloudSync.State(err)
                    else { token = ""; on = com.vlesscardvpn.core.CloudSync.configured(cctx); if (on) com.vlesscardvpn.core.CloudSync.upload(cctx, force = true) else com.vlesscardvpn.core.CloudSync.state.value = com.vlesscardvpn.core.CloudSync.State("Введите токен") }
                }, enabled = !cs.busy) { Text("Сохранить в облако") }
                if (on) OutlinedButton(onClick = { com.vlesscardvpn.core.CloudSync.restore(cctx) }, enabled = !cs.busy) { Text("Загрузить из облака") }
                if (on) TextButton(onClick = { com.vlesscardvpn.core.CloudSync.forget(cctx); on = false }) { Text("Отключить") }
            }
        }
        if (com.vlesscardvpn.BuildConfig.STANDALONE_PREVIEW) {
            Group("VLESS Card Preview") {
                Hint("Отдельная тестовая сборка. Стабильная версия и её настройки остаются на телефоне. Обновления из основного канала отключены.")
            }
        } else Group("Обновление") {
            val upd by com.vlesscardvpn.core.Updater.state.collectAsState()
            val uctx = androidx.compose.ui.platform.LocalContext.current
            Text("Версия ${com.vlesscardvpn.BuildConfig.VERSION_NAME}. Новые версии проверяются при запуске и фоновой задачей Android примерно раз в час. APK скачивается в сети без тарификации, установка — только с вашим подтверждением. Android может отложить фоновую задачу.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            var autoApk by remember { mutableStateOf(com.vlesscardvpn.core.Updater.autoDownload(uctx)) }
            Toggle("Скачивать APK автоматически", "Только сеть без тарификации, без перегрева и низкого заряда. Проверяются SHA-256, пакет, версия и сертификат. Можно отключить; установка не запускается сама.", autoApk) {
                autoApk = it; com.vlesscardvpn.core.Updater.setAutoDownload(uctx, it)
            }
            if (upd.text.isNotEmpty()) Text(upd.text, fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { com.vlesscardvpn.core.Updater.check(force = true, ctx = uctx) }) { Text("Проверить") }
                if (upd.latest.isNotEmpty()) Button(onClick = { com.vlesscardvpn.core.Updater.install(uctx) }, enabled = !upd.busy) { Text("Обновить до ${upd.latest}") }
            }
        }
        Group("Оформление") {
            Toggle("Море на фоне", "Спокойное морское оформление. AMOLED остаётся чёрным; включение моря переключит его на обычную тёмную тему", s.oceanBackground && s.theme != "amoled") { v ->
                set { it.copy(oceanBackground = v, theme = if (v && it.theme == "amoled") "dark" else it.theme) }
            }
            Toggle("Анимация волн", "Не чаще 20 кадров/с. Замирает в фоне, при экономии энергии, низком заряде, нагреве и выключенной системной анимации; фон остаётся виден", s.oceanMotion) { v -> set { it.copy(oceanMotion = v) } }
            Toggle("Заставка при открытии", "Короткая морская заставка без голоса и звука. Коснитесь, чтобы сразу перейти к приложению. При работающем VPN пропускается", s.welcomeSound) { v -> set { it.copy(welcomeSound = v) } }
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("system" to "Системная", "light" to "Светлая", "dark" to "Тёмная", "amoled" to "AMOLED", "you" to "Material You").forEach { (id, t) ->
                    if (id != "you" || Build.VERSION.SDK_INT >= 31) FilterChip(selected = s.theme == id, onClick = { set { it.copy(theme = id) } }, label = { Text(t) })
                }
            }
            Hint("AMOLED — чистый чёрный фон, экономит батарею на OLED-экранах. Material You — цвета ваших обоев (Android 12+).")
        }
        Group("Удобство") { ExperienceSettings() }
        Group("Почему не работает?") {
            val sc = rememberCoroutineScope(); var diag by remember { mutableStateOf("") }; var running by remember { mutableStateOf(false) }
            Hint(diag.ifEmpty { "Проверяет доступ к сайтам и загрузку тестового файла через подключённый VPN. Адрес вашего сервера не отправляется в сервис поиска хостинга." })
            Button(onClick = { running = true; sc.launch { try { diag = com.vlesscardvpn.core.Diagnose.report() } finally { running = false } } },
                enabled = !running, modifier = Modifier.fillMaxWidth()) { Text(if (running) "Проверяю… (~15 с)" else "Найти причину") }
        }
        Group("Маскировка VLESS-сервера") {
            val network = remember { Net.key(ctx) }
            val current = DpiStrategies.resolve(s, network)
            Hint("Параметры ByeDPI/zapret применяются только как транспортная маскировка подключения к VLESS-серверу. Самостоятельный выход в интернет без сервера отключён. Сейчас: ${current.label} · сеть «$network».")
            Button(onClick = { Actions.findDpi() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Подобрать маскировку через VLESS") }
            LiveProgress { it.title.contains("маскировк") || it.title.contains("Проверка маскировки") }
            var showAll by remember { mutableStateOf(false) }
            StrategyRow("Авто — подобранная для сети", s.dpiStrategy == Settings.DPI_AUTO, null) { set { it.copy(dpiStrategy = Settings.DPI_AUTO) } }
            StrategyRow("Своя строка (ниже)", s.dpiStrategy == DpiStrategies.CUSTOM_ID, null) { set { it.copy(dpiStrategy = DpiStrategies.CUSTOM_ID) } }
            val list = if (showAll) DpiStrategies.BUILT_IN else DpiStrategies.BUILT_IN.filter { it.own || s.dpiStrategy == it.id }
            list.forEach { st -> StrategyRow(st.label, s.dpiStrategy == st.id, null) { set { it.copy(dpiStrategy = st.id) } } }
            TextButton(onClick = { showAll = !showAll }) { Text(if (showAll) "Свернуть" else "Все ${DpiStrategies.BUILT_IN.size} транспортных масок") }
            var args by remember(s.byeDpiArgs) { mutableStateOf(s.byeDpiArgs) }
            val parsed = ByeDpiArgs.parse(args, s.byeDpiSni)
            OutlinedTextField(args, { v -> args = v; if (ByeDpiArgs.parse(v, s.byeDpiSni).isSuccess) set { it.copy(byeDpiArgs = v) } },
                label = { Text("Параметры маскировки VLESS") }, modifier = Modifier.fillMaxWidth(),
                isError = parsed.isFailure, supportingText = {
                    val warnings = parsed.getOrNull()?.let { ByeDpiArgs.warnings(it) }.orEmpty()
                    (parsed.exceptionOrNull()?.message ?: warnings.firstOrNull())?.let { Text(it) }
                })
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                (listOf(Settings.DEFAULT_BYEDPI) + ByeDpiArgs.EXAMPLES).distinct().forEach { e ->
                    AssistChip(onClick = { args = e; set { it.copy(byeDpiArgs = e) } }, label = { Text(e, fontSize = 11.sp) })
                }
            }
            Hint("SNI маскировки — часть подключения к серверу; запросы к сайтам всё равно идут через VLESS.")
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ByeDpiArgs.MASK_DOMAINS.forEach { d -> FilterChip(selected = s.byeDpiSni == d, onClick = { set { it.copy(byeDpiSni = d) } }, label = { Text(d) }) }
            }
            OutlinedButton(onClick = { Actions.testByeDpi() }, enabled = !busy) { Text("Проверить маски через сервер") }
        }
                Group("Скрытность") {
        Toggle("Скрытый локальный прокси", "Случайный порт и пароль при каждом подключении — приложения не найдут прокси сканированием 10808 и не смогут им воспользоваться", s.stealthSocks) { v -> set { it.copy(stealthSocks = v) } }
        if (!s.stealthSocks) {
            var port by remember(s.socksPort) { mutableStateOf(s.socksPort.toString()) }
            OutlinedTextField(port, { v -> port = v.filter { it.isDigit() }.take(5); port.toIntOrNull()?.takeIf { it in 1024..65535 }?.let { p -> set { it.copy(socksPort = p) } } },
                label = { Text("Порт SOCKS 127.0.0.1 (без пароля)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        Hint("Проверьте правила вверху экрана. Изменения маршрута вступают в силу после переподключения.")
        OutlinedButton(onClick = { set { it.copy(stealthSocks = true, randomTun = true, autoHeal = true, maskEvolution = true) } }) {
            Text("Включить безопасную маскировку")
        }
        Toggle("Нейтральное уведомление", "В шторке «Синхронизация · Активно» вместо названия VPN", s.quietNotification) { v -> set { it.copy(quietNotification = v) } }
        Toggle("Скорость в уведомлении", "Обновлять ↓↑ раз в 30 секунд (по умолчанию выключено — уведомление не дёргается)", s.notifSpeed) { v -> set { it.copy(notifSpeed = v) } }
        Hint("Иконка и название на рабочем столе")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Apps.DISGUISES.forEach { d ->
                FilterChip(selected = s.disguise == d.id, onClick = { set { it.copy(disguise = d.id) }; Apps.applyDisguise(ctx, d.id) }, label = { Text(d.title) })
            }
        }
        OutlinedButton(onClick = {
            runCatching { ctx.startActivity(Intent(AndroidSettings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }, modifier = Modifier.fillMaxWidth()) { Text("Kill switch: «Постоянная VPN» + «Блокировать без VPN»") }
        Hint("В системных настройках VPN нажмите ⚙ у VLESS Card и включите оба переключателя: при обрыве интернет не пойдёт мимо VPN.")
        if (s.alwaysVpn.isNotEmpty()) {
            Section("Сайты, закреплённые за VLESS")
            Hint("Все остальные сайты тоже идут через VLESS. Нажмите, чтобы убрать закрепление.")
            s.alwaysVpn.forEach { host ->
                TextButton(onClick = { Actions.routeSite(host, "") }) { Text("✕  $host — через VLESS", fontSize = 13.sp) }
            }
        }
        OutlinedButton(onClick = {
            ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,
                "Резервная копия VLESS Card (вставьте в приложении: Серверы → Добавить). Внутри ключи серверов — не пересылайте чужим:\n" + Actions.backup()), "Сохранить резервную копию"))
        }, modifier = Modifier.fillMaxWidth()) { Text("Резервная копия (в Избранное / заметки)") }
        Hint("Копия не зашифрована и содержит ключи серверов и ссылки подписок — храните её только у себя. Настройки, свои серверы и WARP, выученные маскировки и обходы — одной ссылкой. Для нового телефона или после переустановки.")
        OutlinedButton(onClick = { wipeDialog = true }, colors = ButtonDefaults.outlinedButtonColors(contentColor = Bad), modifier = Modifier.fillMaxWidth()) { Text("Стереть все данные") }

        // ---------------- servers
        }
        TorSettingsCard(s, ::set)
        Group("Нагрузка VPN и батарея") {
        val power by com.vlesscardvpn.core.PhonePower.state.collectAsState()
        val sensors by com.vlesscardvpn.core.PhonePower.sensors.collectAsState()
        val owner = LocalLifecycleOwner.current
        LaunchedEffect(owner) { owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { while (true) { com.vlesscardvpn.core.PhonePower.refresh(ctx); kotlinx.coroutines.delay(10000) } } }
        Text(power.reason, color = MaterialTheme.colorScheme.primary)
        Hint(sensors)
        Hint("Лимиты проверок: TCP ${power.tcpParallel}, реальные ${power.realParallel}. VPN и аварийное восстановление не отключаются. Это не физическое охлаждение и не ускоритель других приложений.")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("auto" to "Авто", "balanced" to "Баланс", "eco" to "Экономия", "fast" to "Быстрее").forEach { (id, title) ->
                FilterChip(selected = s.powerProfile == id, onClick = { set { it.copy(powerProfile = id) } }, label = { Text(title) })
            }
        }
        Hint("Профиль «Быстрее» разрешает больше одновременных проверок, но не отменяет защиту батареи и нагрева.")
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(10, 20, 30).forEach { n -> FilterChip(selected = s.batteryThreshold == n,
                onClick = { set { it.copy(batteryThreshold = n) } }, label = { Text("Заряд ≤ $n%") }) }
        }
        Toggle("Тихо с выключенным экраном", "Необязательные задачи спят. В Авто проверка живости и восстановление продолжаются без загрузки видео; при включении экрана — полная перепроверка", s.quietScreen) { v -> set { it.copy(quietScreen = v) } }
        Toggle("Улучшения только на зарядке", "Поиск более быстрых серверов и эволюция ждут зарядку. Восстановление связи — всегда", s.chargeOnly) { v -> set { it.copy(chargeOnly = v) } }
        Toggle("Фоновые улучшения без тарификации", "Не тратить мобильный трафик на необязательные проверки; системная экономия трафика учитывается всегда", s.wifiMaintenance) { v -> set { it.copy(wifiMaintenance = v) } }
        Toggle("Не мешать активному трафику", "Отложить фоновые тесты при потоке свыше 40 КБ/с. Это оценка трафика, а не распознавание звонков", s.protectActiveTraffic) { v -> set { it.copy(protectActiveTraffic = v) } }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(15, 30, 60).forEach { n -> OutlinedButton(onClick = { com.vlesscardvpn.core.PhonePower.pause(n); com.vlesscardvpn.core.PhonePower.refresh(ctx) }) { Text("Пауза $n мин") } }
            TextButton(onClick = { com.vlesscardvpn.core.PhonePower.resume(); com.vlesscardvpn.core.PhonePower.refresh(ctx) }) { Text("Возобновить") }
        }
        Hint("Пауза касается только улучшений, не VPN; после перезапуска приложения сбрасывается. При зарядке тепловая защита начинается раньше (39 °C батареи), возврат — после двух минут устойчивого остывания. Критический статус Android ограничивает нагрузку всегда.")
        }
        Group("Несколько серверов одновременно") {
        Hint("Запросы распределяются между отмеченными серверами; неработающие исключаются автоматически (проверка раз в минуту).")
        Balance.values().forEach { b ->
            RadioRow(s.balance == b, { set { it.copy(balance = b) } }) { Text(b.title) }
        }
        Toggle("Мультиплексирование (mux)", "Меньше новых соединений — меньше рукопожатий, которые видит DPI. Проверки серверов идут с тем же mux. Не для Vision, XHTTP и SOCKS", s.mux) { v -> set { it.copy(mux = v) } }
        Toggle("Менять маскировку при каждом подключении", "Случайная из рабочих, найденных «Подобрать маскировку», — у трафика нет постоянного отпечатка", s.rotateMasks) { v -> set { it.copy(rotateMasks = v) } }
        Toggle("Блокировать рекламу и трекеры", "Встроенный список плюс живой список AdGuard, который обновляется сам каждые 3 дня, без обновления приложения. Рекламу внутри видео YouTube гарантированно не удаляет: она может идти с теми же адресами, что и видео. При сбое сайта выключите", s.blockAds) { v -> set { it.copy(blockAds = v) } }
        if (s.blockAds) {
            val adst by com.vlesscardvpn.core.AdBlockPolicy.statusFlow.collectAsState()
            val adLine = if (adst.domains > 0)
                "В блок-листе ${adst.domains} доменов, обновлён " + android.text.format.DateUtils.getRelativeTimeSpanString(adst.fetchedAt).toString().lowercase()
            else "Блок-лист наполнится после первого подключения (сид-список уже блокирует крупные рекламные сети)"
            Text(adLine, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val adScope = rememberCoroutineScope(); var adBusy by remember { mutableStateOf(false) }
            OutlinedButton(onClick = { adBusy = true; adScope.launch { runCatching { com.vlesscardvpn.core.AdBlockPolicy.refresh(ctx.filesDir) }; adBusy = false } }, enabled = !adBusy) {
                Text(if (adBusy) "Обновляю…" else "Обновить список сейчас")
            }
        }
        Toggle("Режим «Не отслеживается»", "Режет мобильную телеметрию (Firebase/Crashlytics/Sentry/AppsFlyer/TikTok-аналитика) и DoT 853 — приложения не могут обойти DNS приложения и слить телеметрию мимо VPN", s.blockTrackers) { v -> set { it.copy(blockTrackers = v) } }
        Toggle("Ускорение телефона", "Кэш DNS снижает повторные ожидания. MTU выбирается по сети (1280–1400), без гигантских пакетов. Это оптимизация VPN, не ускорение других приложений", s.turbo) { v -> set { it.copy(turbo = v) } }
        var lim by remember(s.monthLimitGb) { mutableStateOf(if (s.monthLimitGb > 0) s.monthLimitGb.toString() else "") }
        OutlinedTextField(lim, { v -> lim = v.filter { it.isDigit() }.take(5); set { it.copy(monthLimitGb = lim.toIntOrNull() ?: 0) } }, singleLine = true,
            label = { Text("Лимит трафика в месяц, ГБ (пусто — без лимита)") }, modifier = Modifier.fillMaxWidth(),
            supportingText = { Text(com.vlesscardvpn.core.Traffic.line(s).first.ifEmpty { "При 90% лимита приостановлю автозамеры скорости. Оценка включает весь трафик приложения и может отличаться от расчёта оператора." }) })
        Toggle("Подключаться после перезагрузки", "Телефон включился — VPN включится сам (если разрешение уже дано)", s.autoStart) { v -> set { it.copy(autoStart = v) } }
        Toggle("Умный YouTube", "Авто: в каждой сети сам сравнивает скорость YouTube через серверы и через обход DPI напрямую к Google. Если обход заметно быстрее — YouTube идёт им, остальное через серверы. Сломается — сам вернёт серверы", s.smartYoutube) { v -> set { it.copy(smartYoutube = v, ytDpi = emptyMap()) } }
        Toggle("Автопилот помощника", "Пока VPN включён, помощник сам следит за связью: пропал интернет — чинит (серверы, маски, обход DPI), маска тяжёлая — ищет лёгкую. Обо всём пишет в помощнике", s.autopilot) { v -> set { it.copy(autopilot = v) } }
        Toggle("Охлаждение", "Снижает только нагрузку VPN: пауза необязательных задач, ограничение параллелизма, возврат после устойчивого остывания. Настройки пакетов и масок не меняются; критическая защита действует всегда", s.autoCool) { v -> set { it.copy(autoCool = v) } }
        Toggle("Под приложение", "Видит, что открыто: Gemini, ChatGPT, Claude, Spotify, Netflix — сам переключит на серверы страны, где они работают (США, Нидерланды…); YouTube — ускорит видео для этой сети", s.appAware) { v -> set { it.copy(appAware = v) } }
        if (s.appAware && !com.vlesscardvpn.core.AppWatch.hasAccess(ctx)) TextButton(onClick = { com.vlesscardvpn.core.AppWatch.openAccess(ctx) }) { Text("Разрешить «Доступ к истории использования»") }
        Toggle("GPS под страну сервера", "Пока включён VPN, телефон «окажется» в столице страны сервера (подмена местоположения Android). Нужно выбрать VLESS Card в Параметрах разработчика → «Приложение для фиктивных местоположений»", s.gpsSpoof) { v -> set { it.copy(gpsSpoof = v) }; if (!v) com.vlesscardvpn.core.GpsMock.stop(ctx) }
        if (s.gpsSpoof) {
            val g by com.vlesscardvpn.core.GpsMock.state.collectAsState()
            if (g.isNotEmpty()) Text(g, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { com.vlesscardvpn.core.GpsMock.openDevSettings(ctx) }) { Text("Открыть параметры разработчика") }
        }
        Toggle("Фоновое ускорение", "Готовит кандидатов и периодически сравнивает маршруты. В Авто поиск продолжается после подключения; применение требует заметного улучшения или восстановления связи. При нагрузке и ограничениях питания — пауза", s.autoOptimize) { v -> set { it.copy(autoOptimize = v) } }
        Toggle("Самовосстановление", "Если проверка после подключения не прошла: другая рабочая маскировка → новый подбор → (Авто) обход DPI без сервера", s.autoHeal) { v -> set { it.copy(autoHeal = v) } }

        }
        Group("Через VPN только эти сервисы") {
        Hint("Ничего не отмечено — через VPN весь трафик. Отмечено — только эти сервисы, остальное напрямую (быстрее, банки и Госуслуги видят обычный IP).")
        com.vlesscardvpn.core.Services.ALL.forEach { sv ->
            CheckRow(sv.id in s.services, { v -> set { it.copy(services = if (v) (it.services + sv.id).distinct() else it.services - sv.id) } }) {
                Text(sv.title, fontSize = 14.sp)
            }
        }

        }
        Group("Режим «Прокси»") {
        Hint("Без VPN-значка: приложения сами ходят через SOCKS5 127.0.0.1:${s.socksPort} или HTTP 127.0.0.1:${s.httpPort} (Telegram, браузеры, торренты).")
        var port by remember(s.socksPort) { mutableStateOf(s.socksPort.toString()) }
        OutlinedTextField(port, { v -> port = v; v.toIntOrNull()?.takeIf { it in 1024..65534 }?.let { p -> set { it.copy(socksPort = p) } } },
            label = { Text("Порт SOCKS5 (HTTP = +1)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Toggle("Раздавать в Wi-Fi / точку доступа", "Другие устройства подключаются к IP телефона (без пароля — только в своей сети)", s.lanShare) { v -> set { it.copy(lanShare = v) } }
        OutlinedButton(onClick = {
            runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("tg://socks?server=127.0.0.1&port=${s.socksPort}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }, modifier = Modifier.fillMaxWidth()) { Text("Добавить прокси в Telegram") }

        }
        Group("WARP") {
        Toggle("WARP через сервер", "Телефон → ваш сервер (с маскировкой) → Cloudflare WARP → интернет. Работает, даже когда оператор режет WARP напрямую. Сайты видят адрес Cloudflare — меньше капч и блокировок по IP сервера. Нужны аккаунт WARP (Серверы → «WARP») и хотя бы один обычный сервер", s.warpChain) { v -> set { it.copy(warpChain = v) } }
        Hint("Серверы → «WARP» создаёт аккаунты и подбирает точки входа. Ключ WARP+ ускоряет WARP (вставьте один или целый пост с ключами).")
        var wk by remember(s.warpKeys) { mutableStateOf(s.warpKeys) }
        OutlinedTextField(wk, { v -> wk = v; set { it.copy(warpKeys = v) } }, label = { Text("Свой ключ WARP+ (xxxxxxxx-xxxxxxxx-xxxxxxxx)") },
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp, max = 140.dp))
        if (s.warpKeys.isNotBlank()) Hint("Найдено ключей: ${com.vlesscardvpn.core.WarpKeys.parse(s.warpKeys).size}")
        Toggle("Встроенные ключи WARP+", "${com.vlesscardvpn.core.WarpKeys.BUILT_IN.size} публичных ключей: пробуются по очереди, если своего нет или он занят", s.warpBuiltinKeys) { v -> set { it.copy(warpBuiltinKeys = v) } }
        var keysDialog by remember { mutableStateOf(false) }
        val okKeys = (com.vlesscardvpn.core.WarpKeys.parse(s.warpKeys) + com.vlesscardvpn.core.WarpKeys.BUILT_IN).distinct()
            .count { com.vlesscardvpn.core.WarpKeys.status(s.warpKeyStatus, it) == com.vlesscardvpn.core.WarpKeys.OK }
        OutlinedButton(onClick = { keysDialog = true }, modifier = Modifier.fillMaxWidth()) {
            Text("Ключи WARP+: выбрать и включить" + if (okKeys > 0) " (рабочих: $okKeys)" else "")
        }
        if (keysDialog) WarpKeysDialog(onDismiss = { keysDialog = false })
        OutlinedButton(onClick = { Actions.setupWarp() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Настроить WARP сейчас") }

        }
        MyMasksSection()

        Group("Лаборатория маскировок") {
        Toggle("Адаптивные Hello-эксперименты", "Эксперимент: выбор из восьми TLS/Hello-профилей: сглаженная измеренная задержка плюс исследование альтернатив; неизвестное не считается отказом. До двух вариантов на сервер. Может увеличить время поиска; не включает WebRTC/QUIC-протокол.", s.experimentalMaskLab) { v -> set { it.copy(experimentalMaskLab = v) } }
        Hint("Только при неудаче обычного Auto. Рабочий маршрут не переключается ради эксперимента; для выбора нужны HTTPS и Telegram. В паспорте — обезличенные счётчики текущего сеанса.")
        }
        Group("Подбор маскировки: что перебирать") {
        Hint("Ничего не отмечено — все виды. Меньше видов — быстрее подбор. Сервер перестаёт перебираться после 3 рабочих масок.")
        com.vlesscardvpn.xray.Masks.FAMILIES.forEach { (id, title) ->
            CheckRow(id in s.maskFamilies, { v -> set { it.copy(maskFamilies = if (v) (it.maskFamilies + id).distinct() else it.maskFamilies - id) } }) {
                Text(title, fontSize = 14.sp)
            }
        }
        Hint("Отпечатки браузера (TLS)")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            com.vlesscardvpn.xray.Masks.FINGERPRINTS.forEach { fp ->
                FilterChip(selected = fp in s.maskFps, onClick = { set { it.copy(maskFps = if (fp in it.maskFps) it.maskFps - fp else it.maskFps + fp) } }, label = { Text(fp) })
            }
        }

        }
        Group("DNS через туннель") {
        if (s.tunnelOnly) Hint("В строгом режиме действуют только зашифрованные DNS через VPN. Ручной выбор сохранён.") else {
        Toggle("Автовыбор DNS", "Первый успешный ответ от трёх шифрованных DNS через туннель. RU-DNS для прямых сайтов настраивается отдельно.", s.dnsAuto) { v -> set { it.copy(dnsAuto = v) } }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Settings.DNS_PRESETS.forEach { (n, u) -> FilterChip(selected = !s.dnsAuto && s.dnsUrl == u, onClick = { set { it.copy(dnsUrl = u, dnsAuto = false) } }, label = { Text(n) }) }
        }
        }

        }
        Group("Подписки") {
        Toggle("Обновлять автоматически", "При запуске и перед «Авто», если старше 12 часов", s.autoUpdateSubs) { v -> set { it.copy(autoUpdateSubs = v) } }
        Hint("Отметьте источники (${s.subscriptions.size} выбрано). Белые списки — для мобильного интернета, когда открываются только российские сайты.")
        com.vlesscardvpn.model.Subs.CATALOG.groupBy { it.group }.forEach { (group, items) ->
            Text(group, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            items.forEach { src ->
                CheckRow(src.url in s.subscriptions, { v -> set { it.copy(subscriptions = if (v) (it.subscriptions + src.url).distinct() else it.subscriptions - src.url) } }) {
                    Text(src.title, fontSize = 13.sp)
                }
            }
        }
        val catalog = remember { com.vlesscardvpn.model.Subs.CATALOG.map { it.url }.toSet() }
        s.subInfo.filter { it.key in s.subscriptions }.forEach { (u, i) ->
            val line = Actions.subLine(i)
            if (line.isNotEmpty()) Hint("«${i.title.ifEmpty { com.vlesscardvpn.model.Subs.title(u) }}»: $line")
        }
        var subs by remember(s.subscriptions) { mutableStateOf(s.subscriptions.filter { it !in catalog }.joinToString("\n")) }
        OutlinedTextField(subs, { v -> subs = v; set { it.copy(subscriptions = it.subscriptions.filter { u -> u in catalog } + v.lines().map { l -> l.trim() }.filter { l -> l.startsWith("http") }) } },
            label = { Text("Свои ссылки подписок, по одной в строке") }, modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { set { it.copy(subscriptions = Settings.DEFAULT_SUBSCRIPTIONS) } }) { Text("Стандартные") }
            TextButton(onClick = { set { it.copy(subscriptions = (com.vlesscardvpn.model.Subs.CATALOG.map { c -> c.url } + it.subscriptions).distinct()) } }) { Text("Все") }
            TextButton(onClick = { Actions.refreshSubscriptions() }, enabled = !busy) { Text("Обновить сейчас") }
        }

        }
        Group("Проверка") {
        var url by remember(s.testUrl) { mutableStateOf(s.testUrl) }
        OutlinedTextField(url, { v -> url = v; if (v.startsWith("https://")) set { it.copy(testUrl = v) } }, label = { Text("Адрес для пинга") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        Text(XrayCore.version(), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (wipeDialog) AlertDialog(onDismissRequest = { wipeDialog = false },
        title = { Text("Стереть всё?") }, text = { Text("VPN отключится, удалятся локальные серверы, подписки, обучение, токены и настройки. Копии, которые вы сохраняли в GitHub или отправляли в заметки, не удаляются.") },
        confirmButton = { TextButton(onClick = { wipeDialog = false; com.vlesscardvpn.vpn.TunnelService.stop(ctx); Actions.wipe(); Apps.applyDisguise(ctx, "") }) { Text("Стереть", color = Bad) } },
        dismissButton = { TextButton(onClick = { wipeDialog = false }) { Text("Отмена") } })
}

@Composable
fun AppsDialog(s: Settings, onDismiss: () -> Unit, onSave: (List<String>, Boolean) -> Unit) {
    val ctx = LocalContext.current
    val all = remember { Apps.launcherApps(ctx) }
    var chosen by remember { mutableStateOf(s.apps.toSet()) }
    var only by remember { mutableStateOf(s.onlyApps) }
    var q by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(if (only) "Только эти — через VPN" else "Эти — без VPN") },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Режим «только отмеченные через VPN»", Modifier.weight(1f), fontSize = 13.sp); Switch(only, { only = it })
                }
                TextButton(onClick = { chosen = chosen + all.map { it.pkg }.filter { it in Apps.RU_SENSITIVE }; only = false }) {
                    Text("Отметить банки, Госуслуги, маркетплейсы, VK, Яндекс")
                }
                OutlinedTextField(q, { q = it }, label = { Text("Поиск") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(all.filter { q.isBlank() || it.label.contains(q, true) || it.pkg.contains(q, true) }, key = { it.pkg }) { a ->
                        CheckRow(a.pkg in chosen, { chosen = if (it) chosen + a.pkg else chosen - a.pkg }) {
                            Column { Text(a.label, fontSize = 14.sp); Text(a.pkg, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(chosen.toList().sorted(), only); onDismiss() }) { Text("Сохранить") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } })
}

@Composable
private fun StrategyRow(label: String, selected: Boolean, r: Actions.DpiResult?, onClick: () -> Unit) {
    RadioRow(selected, onClick) {
        Text(label, Modifier.weight(1f), fontSize = 13.sp)
        if (r != null) Text(if (!r.ok) "✗" else if (r.score >= 0) "✓ ${r.score}/${Tester.DPI_SITES.size * 2} · ${r.ms} мс" else "✓ ${r.ms} мс", color = if (r.ok) Good else Bad, fontSize = 12.sp)
    }
}

/** One UI-style group: a rounded card with a title; tap the title to fold it (the state is kept while the app lives). */
private val folded = androidx.compose.runtime.mutableStateMapOf<String, Boolean>()
@Composable private fun Group(t: String, content: @Composable ColumnScope.() -> Unit) {
    val open = folded[t] != true
    androidx.compose.material3.Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp).animateContentSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = if (open) "Свернуть" else "Развернуть") { folded[t] = open }
                .semantics { stateDescription = if (open) "Развёрнуто" else "Свёрнуто" }, verticalAlignment = Alignment.CenterVertically) {
                Text(t, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                Text(if (open) "▴" else "▾", fontSize = 18.sp, color = MaterialTheme.colorScheme.primary)
            }
            if (open) content()
        }
    }
}
@Composable private fun Section(t: String) = Text(t, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, modifier = Modifier.padding(top = 8.dp))
@Composable private fun Hint(t: String) = Text(t, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable private fun Toggle(t: String, hint: String?, v: Boolean, on: (Boolean) -> Unit) =
    SwitchRow(v, on) {
        Column(Modifier.weight(1f)) { Text(t, fontSize = 14.sp); if (hint != null) Text(hint, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
