package com.vlesscardvpn.core

import com.vlesscardvpn.model.Mode
import com.vlesscardvpn.xray.Mask
import com.vlesscardvpn.xray.Masks
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * «Помощник»: a chat about everything the app has measured (mask statistics per network, servers, speed, the phone),
 * and it runs the app for you: masks, Auto, YouTube speed-up, settings.
 * Not a large language model: it understands questions by key words (in Russian, typos tolerated by stems) and
 * answers from real data — what the network learned about this provider, the best masks, servers, speed, YouTube.
 * Buttons under an answer start the matching action; its result comes back into the chat.
 */
object Assistant {
    data class Btn(val label: String, val cmd: String)
    /** [auto]: an order («ускорь YouTube») — the first button runs right away. */
    data class Msg(val mine: Boolean, val text: String, val buttons: List<Btn> = emptyList(), val auto: Boolean = false)

    const val HELLO = "Привет! Я помощник VLESS Card. Спросите, что режут в вашей сети, какая маска лучше, почему медленно, " +
        "что с телефоном — или скажите, что сделать: «ускорь YouTube», «смени маску», «облегчи маску», «включи авто», «включи турбо»."
    val START = listOf(Btn("Что режут в моей сети?", "что режут в моей сети"), Btn("Лучшие маски", "какие маски лучше"),
        Btn("Почему медленно?", "почему медленно"), Btn("Что ты умеешь?", "помощь"))

    val messages = MutableStateFlow(listOf(Msg(false, HELLO, START)))

    /** Facts the answer is built from (filled from the store in the app, by hand in tests). */
    data class Facts(
        val net: String, val stats: Map<String, MaskStat>, val connected: Boolean, val route: String, val check: String,
        val servers: Int, val working: Int, val best: List<Triple<String, Int, Int>>,   // name, ms, kbps
        val mode: Mode, val ytDpi: Boolean?, val dpiKnown: Boolean, val selectedMask: Mask?,
        val phone: PhoneInfo? = null,
    )

    private fun has(q: String, vararg stems: String) = stems.any { q.contains(it) }

    /** Answer to [question]: text + action buttons. Pure (no side effects) — the commands run in [send]. */
    fun answer(question: String, f: Facts): Msg {
        val q = question.lowercase().replace('ё', 'е').trim()
        val host = Regex("([a-z0-9-]+\\.)+[a-z]{2,}").find(q)?.value
        return when {
            q.isEmpty() -> Msg(false, "Напишите вопрос 🙂", START)
            host != null && has(q, "сайт", "открыва", "провер", "работает", "не грузит", "не заход", "билет", "http") || host != null && q == host ->
                Msg(false, "Проверяю $host тремя путями: напрямую, через VPN и через обход DPI…", listOf(Btn("Проверить $host", "!site $host")))
            has(q, "сайт", "билет", "страниц") && has(q, "не открыва", "не заход", "не грузит", "медленно гру", "долго гру") ->
                Msg(false, "Пришлите адрес сайта (например, tickets.example.ru) — проверю его напрямую, через VPN и через обход DPI и сам направлю туда, где он открывается. " +
                    "Из Telegram: в открытой странице ⋮ → «Копировать ссылку» и вставьте сюда.")
            // Device requests must win before generic acceleration/YouTube matching.
            has(q,"телефон","устройств","смартфон","батаре","заряд","памят") && has(q,"ускор","разгон","оптимиз","охлад","остуди","снизь","эконом") ->
                Msg(false,"Проверю датчики телефона и дам рекомендации. VPN, маски и выбранный параллелизм не меняю.",listOf(Btn("Диагностика телефона","!device")),auto=true)
            // ---- orders: done right away
            has(q, "ускор", "быстрее", "разгон", "оптимиз", "тормоз") && has(q, "ютуб", "youtube", "видео", "ютьюб") || has(q, "ускорь", "оптимизируй", "разгони") ->
                Msg(false, "Проверю скорость YouTube через VLESS и сравню проверенные серверы. Ускорение не гарантируется; настройки телефона не меняю.", listOf(Btn("Ускорить YouTube", "!yt")), auto = true)
            has(q, "облегч", "легкую маск", "легче маск") -> Msg(false, "Пробую лёгкие маски вместо тяжёлых (мелкие пакеты, один поток) — они быстрее.", listOf(Btn("Облегчить маски", "!lighten")), auto = true)
            has(q, "смени маск", "другую маск", "поменяй маск", "следующую маск", "переключи маск") -> Msg(false, "Переключаю серверы на следующую проверенную маску.", listOf(Btn("Сменить маску", "!nextmask")), auto = true)
            has(q, "кости", "брось кости", "случайную маск", "рандомную маск", "рулетка") -> Msg(false, "Брошу кости: случайная лёгкая маска на каждый выбранный сервер — самый быстрый способ найти работающую.", listOf(Btn("Бросить кости", "!dice"), Btn("Сменить маску", "!nextmask")), auto = true)
            has(q, "кости", "брось", "подкинь кости", "угадай маску", "рулетка") -> Msg(false, "Бросаю кости: случайная маска из подходящих. Проверенные не потеряются — вернуться можно «Сменить маску».", listOf(Btn("Бросить кости", "!dice")), auto = true)
            has(q, "включи авто", "режим авто", "на авто", "авто режим", "поставь авто") -> Msg(false, "Включаю режим «Авто».", listOf(Btn("Режим «Авто»", "!auto")), auto = true)
            has(q, "отключи впн", "выключи впн", "отключи vpn", "выключи vpn", "отключись") -> Msg(false, "Отключаю VPN.", listOf(Btn("Отключить", "!disconnect")), auto = true)
            has(q, "подключи", "включи впн", "включи vpn", "подключись", "запусти впн") -> Msg(false, "Подключаю VPN.", listOf(Btn("Подключить", "!connect")), auto = true)
            has(q, "автопилот", "сам улучша", "сам чини", "следи за", "сам следи", "улучшай сам") -> {
                val off = has(q, "выключи", "отключи", "не надо")
                Msg(false, if (off) "Выключаю автопилот." else "Включаю автопилот: пока VPN включён, сам чиню связь и облегчаю маски, а заодно прямо сейчас улучшаю соединение.",
                    listOf(Btn("Применить", "!set autopilot ${if (off) "off" else "on"}")), auto = true)
            }
            has(q, "улучши соедин", "улучши связь", "улучши интернет", "сделай лучше", "улучши всё", "улучши все", "оптимизируй всё", "оптимизируй все") ->
                Msg(false, "Улучшаю всё: проверяю серверы и маски, облегчаю тяжёлые, ускоряю YouTube и выбираю самые быстрые.", listOf(Btn("Улучшить", "!yt")), auto = true)
            has(q, "варп", "warp", "клаудфлер", "cloudflare") -> {
                val st = Store.state.value
                val acc = st.servers.any { Masks.isWarp(it) }
                val off = has(q, "выключи", "отключи", "не надо")
                when {
                    off -> Msg(false, "Выключаю «WARP через сервер».", listOf(Btn("Применить", "!set warpChain off")), auto = true)
                    !acc -> Msg(false, "Аккаунта WARP ещё нет — создам (если Cloudflare закрыт, регистрирую через обход DPI или VPN), потом включу «WARP через сервер»: так WARP работает, даже когда оператор режет его напрямую.", listOf(Btn("Создать WARP", "!warp")), auto = true)
                    else -> Msg(false, "Включаю «WARP через сервер»: трафик идёт на ваш сервер с маскировкой, а оттуда в Cloudflare WARP. Оператор видит только маску, сайты — адрес Cloudflare.", listOf(Btn("Применить", "!set warpChain on")), auto = true)
                }
            }
            has(q, "почему не работ", "почему не подкл", "диагност", "что не так", "в чём причин", "в чем причин", "заморозк") -> Msg(false, "Проверю причину: белые списки, блокировку серверов по IP или по имени (SNI) и «заморозку» загрузки внутри VPN.", listOf(Btn("Проверить", "!diag")), auto = true)
            has(q, "оживи", "нерабочие сервер", "мёртвые сервер", "мертвые сервер", "дохлые", "не работают сервер", "чистый ip", "чистые ip") -> Msg(false, "Попробую оживить нерабочие серверы за Cloudflare: тот же сервер часто отвечает на другом адресе Cloudflare, если оператор заблокировал только его IP.", listOf(Btn("Оживить", "!revive")), auto = true)
            has(q, "белые списк", "белый спис", "белых спис", "вайтлист", "whitelist") -> Msg(false, "Проверю доступность сайтов только через выбранный VLESS-сервер. Проверки напрямую отключены.", listOf(Btn("Проверить маршрут", "!wl")), auto = true)
            has(q, "охлад", "греет", "горяч", "нагрел", "нагрев", "температур", "перегр") -> Msg(false, cooling(f), listOf(Btn("Снизить нагрузку", "!cool")), auto = has(q, "охлади", "остуди", "снизь"))
            has(q,"автоускор") -> Msg(false,"Проверю датчики телефона; VPN не меняю.",listOf(Btn("Диагностика телефона","!device")),auto=true)
            has(q, "gps", "геолок", "местополож", "локаци", "геопоз", "жпс") -> {
                val off = has(q, "выключи", "отключи", "убери", "верни")
                Msg(false, if (off) "Выключаю подмену GPS — вернётся настоящее местоположение." else "Включаю GPS под страну сервера. Если Android не даст — подскажу, где разрешить.",
                    listOf(Btn("Применить", "!set gps ${if (off) "off" else "on"}")), auto = true)
            }
            has(q, "под приложени", "подстраива", "gemini", "джемини", "гемини", "chatgpt", "чатгпт") -> {
                val off = has(q, "выключи", "отключи", "не надо")
                Msg(false, if (off) "Выключаю подстройку под приложения." else "Включаю подстройку: открыли Gemini/ChatGPT — переключу на серверы страны, где они работают (США, Нидерланды…), YouTube — ускорю.",
                    listOf(Btn("Применить", "!set appAware ${if (off) "off" else "on"}")), auto = true)
            }
            has(q, "реклам") && has(q, "ютуб", "youtube", "ютьюб") -> Msg(false, "Блокировку рекламы включаю: режу рекламные серверы Google/YouTube (баннеры, рекламу в браузере и других приложениях). Честно: ролики-вставки внутри приложения YouTube идут с тех же серверов, что и само видео, — VPN их не отличит, не сломав видео. Без них — YouTube ReVanced (приложение поддерживается: ускорение видео работает и в нём) или YouTube Premium.", listOf(Btn("Включить", "!set blockAds on")), auto = true)
            has(q, "промокод", "промо-код", "скидк", "акци", "лучшие предложен", "топовые предложен") -> Msg(false, "Промокоды сам искать и вводить в чужих сервисах я не могу: VPN не имеет доступа к вашим аккаунтам и приложениям (и вводить коды от вашего имени без вас было бы небезопасно). Зато могу открыть сервис из страны, где он дешевле или доступен, — скажите какой.")
            has(q, "турбо", "ускорение телефона", "реклам", "quic") && has(q, "включи", "выключи", "отключи", "убери", "блокир") -> {
                val off = has(q, "выключи", "отключи") && !has(q, "реклам") || has(q, "реклам") && has(q, "не блокир", "покажи рекламу", "выключи блок", "отключи блок")
                val key = when { has(q, "реклам") -> "blockAds"; has(q, "quic") -> "blockQuic"; else -> "turbo" }
                Msg(false, "Меняю настройку.", listOf(Btn("Применить", "!set $key ${if (off) "off" else "on"}")), auto = true)
            }
            has(q, "телефон", "устройств", "батаре", "памят", "андроид", "android", "смартфон", "заряд", "озу") -> Msg(false, phone(f),
                (if (f.phone?.batteryOptimized == true) listOf(Btn("Разрешить работу в фоне", "!battery")) else emptyList()) + Btn("Ускорить YouTube", "!yt"))
            has(q, "тор", "tor", "лук", "луковичн", "onion", "анонимн") -> {
                val off = has(q, "выключи", "отключи", "не надо", "убери")
                when {
                    off -> Msg(false, "Выключаю Tor через VLESS.", listOf(Btn("Применить", "!set torAll off")), auto = true)
                    has(q, "мост", "маски тор", "obfs", "снежинк", "snowflake", "бридж") -> Msg(false, "В приложение встроены мостовые транспорты obfs4 и WebTunnel. Они могут помочь при блокировке обычного Tor, но доступность у оператора не гарантируется. Snowflake и Meek не встроены. Мосты и ротация настраиваются в разделе Tor; он доступен и с главного экрана.", listOf(Btn("Открыть настройки", "!settings")))
                    has(q, "отдельн", "напрям", "мимо vpn", "свой путь") -> Msg(false, "Отдельный Tor без VLESS отключён. Tor может работать только поверх проверенного VLESS-сервера; при недоступном сервере прямой выход не включается.", listOf(Btn("Tor через VLESS", "!set torAll on"), Btn("Мосты Tor", "тор мосты")))
                    else -> Msg(false, "Tor подключается вторым шагом после VLESS: TCP идёт через Tor, UDP и звонки остаются на VLESS. Без рабочего VLESS-сервера Tor не стартует.", listOf(Btn("Включить Tor через VLESS", "!set torAll on"), Btn("Мосты Tor", "тор мосты")))
                }
            }
            has(q, "привет", "здравств", "кто ты", "ты кто") -> Msg(false, HELLO, START)
            has(q, "умеешь", "помощь", "help", "команд", "что можешь") -> Msg(false, HELP, START)
            has(q, "обуч", "статист", "сколько провер") -> Msg(false, "Знаю результаты ${f.stats.values.sumOf { it.ok + it.fail }} проверок масок в сети «${f.net}» (${f.stats.size} разных масок). Каждый подбор маскировки добавляет новые.", listOf(Btn("Что режут в моей сети?", "что режут")))
            has(q, "режут", "блокир", "провайдер", "оператор", "тспу", "dpi", "что в сети", "моей сети", "сеть") -> Msg(false, insights(f), listOf(Btn("Подобрать маскировку", "!masks"), Btn("Лучшие маски", "лучшие маски")))
            has(q, "подбер", "найди маск", "подобр", "новую маск") -> Msg(false, "Запускаю подбор маскировки для выбранных серверов — сначала пробую те, что уже проходили в этой сети.", listOf(Btn("Подобрать маскировку", "!masks")))
            has(q, "маск", "маскир") -> Msg(false, topMasks(f), listOf(Btn("Подобрать маскировку", "!masks")))
            has(q, "ютуб", "youtube", "видео") -> Msg(false, youtube(f), listOf(Btn("Измерить скорость", "!speed")))
            has(q, "медлен", "тормоз", "скорост", "лагает", "долго") -> Msg(false, slow(f), listOf(Btn("Измерить скорость", "!speed"), Btn("Проверить серверы", "!test")))
            has(q, "не работ", "не подключ", "нет интернет", "отвал", "сломал", "проблем", "ошибк") -> Msg(false, broken(f), listOf(Btn("Проверить серверы", "!test"), Btn("Подобрать маскировку", "!masks")))
            has(q, "сервер", "лучший", "быстр") -> Msg(false, servers(f), listOf(Btn("Проверить серверы", "!test")))
            has(q, "спасиб", "круто", "класс") -> Msg(false, "Пожалуйста! Чем больше подборов, тем точнее я угадываю маски для ваших сетей.")
            else -> Msg(false, "Не понял вопрос. " + HELP, START)
        }
    }

    private fun cooling(f: Facts): String =
        "Проверю температуру и дам советы по доступным датчикам. Не меняю VPN, маски, MTU или число параллельных проверок. Настройки других приложений автоматически не меняются."

    private fun phone(f: Facts): String {
        val p = f.phone ?: return "Не удалось прочитать данные телефона."
        val pr = p.problems()
        return p.text() + "\n" + if (pr.isEmpty()) "Ничего не мешает VPN ✓" else "Что мешает VPN:\n" + pr.joinToString("\n") { "• $it" }
    }

    const val HELP = "Я понимаю и выполняю: «ускорь YouTube», «облегчи маску», «смени маску», «включи авто», «подключи / отключи VPN», " +
        "«включи турбо», «блокируй рекламу», «что с телефоном». Отвечаю на вопросы вроде: «что режут в моей сети», «какие маски лучше», «подбери маску», «почему медленно», " +
        "«как YouTube», «не работает», «лучшие серверы», «проверь rutracker.org», «как ты обучена», «сбрось обучение»."

    private fun pct(p: Double) = "${(p * 100).toInt()}%"
    private fun total(f: Facts) = f.stats.values.sumOf { it.ok + it.fail }
    private fun know(f: Facts) = total(f) >= 20
    private fun brainNote(f: Facts) = if (know(f)) "" else "Пока мало данных — после первого «Подобрать маскировку» начну подсказывать."

    /** Tricks: how to recognize each in a mask. */
    private val TRICKS: List<Pair<String, (Mask) -> Boolean>> = listOf(
        "дробление TLS hello" to { m -> m.packets.isNotEmpty() },
        "«ступеньки» кусков" to { m -> m.lengths.isNotEmpty() },
        "обход DPI под Xray" to { m -> m.dpi.isNotEmpty() },
        "белый SNI" to { m -> m.sni.isNotEmpty() },
        "узкий канал (MSS)" to { m -> m.mss > 0 },
        "один поток (mux)" to { m -> m.mux },
        "отпечаток Firefox" to { m -> m.fingerprint == "firefox" },
        "отпечаток Safari" to { m -> m.fingerprint == "safari" },
        "ALPN http/1.1" to { m -> m.alpn == "http/1.1" },
        "быстрый старт (TFO)" to { m -> m.tfo },
        "путь через IPv6" to { m -> m.ipv6 },
    )

    /** Per trick: success share of masks with it minus without it, on this network (only tricks tried ≥ 3 times both ways). */
    fun effects(stats: Map<String, MaskStat>): List<Pair<String, Double>> {
        val rows = stats.mapNotNull { (id, st) -> Masks.byId(id)?.let { it to st } }
        fun rate(l: List<Pair<Mask, MaskStat>>): Double? { val ok = l.sumOf { it.second.ok }; val n = l.sumOf { it.second.ok + it.second.fail }; return if (n < 3) null else ok.toDouble() / n }
        return TRICKS.mapNotNull { (name, has) ->
            val (y, n) = rows.partition { has(it.first) }
            val a = rate(y); val b = rate(n)
            if (a == null || b == null) null else name to a - b
        }.sortedByDescending { it.second }
    }

    /** Share of plain connections (no tricks at all) that passed here; null = not tried enough. */
    private fun plainRate(f: Facts): Double? = f.stats.mapNotNull { (id, st) -> Masks.byId(id)?.takeIf { m -> TRICKS.none { it.second(m) } }?.let { st } }
        .let { l -> val n = l.sumOf { it.ok + it.fail }; if (n < 3) null else l.sumOf { it.ok }.toDouble() / n }

    private fun insights(f: Facts): String {
        if (!know(f)) return "Про сеть «${f.net}» я пока мало знаю (${total(f)} проверок). " + brainNote(f)
        val e = effects(f.stats)
        val p0 = plainRate(f)
        val up = e.filter { it.second > 0.05 }.take(4); val down = e.filter { it.second < -0.05 }.takeLast(3).reversed()
        return buildString {
            append("Сеть «${f.net}», по ${total(f)} проверкам масок.")
            if (p0 != null) append(" Обычное соединение без хитростей прошло в ${pct(p0)} случаев" + if (p0 < 0.4) " — низкая доля успеха; сама по себе она не доказывает блокировку DPI." else if (p0 < 0.75) " — результаты нестабильны; причина ещё не установлена." else " — высокая доля успеха в этих измерениях, не гарантия доступности.")
            if (up.isNotEmpty()) append("\nПомогает: " + up.joinToString(", ") { "${it.first} (+${pct(it.second)})" } + ".")
            if (down.isNotEmpty()) append("\nМешает: " + down.joinToString(", ") { "${it.first} (−${pct(-it.second)})" } + ".")
            if (up.isEmpty() && down.isEmpty()) append("\nЗаметной разницы между приёмами нет — выбирайте по скорости.")
            if (f.dpiKnown) append("\nЕсть история DPI-проверок; она не заменяет рабочий VLESS-сервер.")
        }
    }

    private fun topMasks(f: Facts): String {
        val cur = f.selectedMask?.let { m -> "Сейчас у лучшего сервера: ${m.title}" + (f.stats[m.id]?.let { " (прошла ${it.ok} из ${it.ok + it.fail})" } ?: "") + "." } ?: ""
        val list = f.stats.entries.filter { it.value.ok > 0 }.mapNotNull { (id, st) -> Masks.byId(id)?.let { it to st } }
            .sortedWith(compareByDescending<Pair<Mask, MaskStat>> { it.second.score - Masks.cost(it.first) * 0.03 }).take(5)
        if (list.isEmpty()) return listOf(cur, "Рейтинг масок появится после первого подбора маскировки.").filter { it.isNotEmpty() }.joinToString("\n")
        return (if (cur.isNotEmpty()) cur + "\n" else "") + "Лучшие в «${f.net}» по проверкам:\n" +
            list.mapIndexed { i, (m, st) -> "${i + 1}. ${m.title} — прошла ${st.ok} из ${st.ok + st.fail}" + if (Masks.cost(m) >= 2) " (тяжёлая, медленнее)" else "" }.joinToString("\n")
    }

    private fun youtube(f: Facts) = when {
        f.ytDpi == true -> "Сохранён старый результат сравнения DPI. Он не подтверждает текущий маршрут YouTube; прямой обход вместо VLESS не включается."
        f.ytDpi == false -> "Есть прошлое сравнение в пользу сервера. Текущую доступность YouTube нужно подтвердить свежей сервисной проверкой."
        f.mode != Mode.AUTO -> "«Умный YouTube» работает только в режиме «Авто»."
        else -> "Текущий результат YouTube ещё не подтверждён. Можно запустить проверку через выбранный VLESS-сервер."
    } + (f.best.firstOrNull()?.let { (n, _, k) -> if (k > 0) "\nЛучший сервер ($n) качает ${"%.1f".format(k / 1000.0)} Мбит/с" + if (k < 3000) " — для HD мало." else "." else "" } ?: "")

    private fun slow(f: Facts) = buildString {
        if (!f.connected) { append("VPN сейчас выключен. Подключитесь — тогда смогу измерить."); return@buildString }
        append("Маршрут: ${f.route}.")
        f.selectedMask?.let { if (Masks.cost(it) >= 2) append("\nМаска «${it.title}» тяжёлая (мелкие пакеты/один поток) — это режет скорость. Я уже ищу лёгкую в фоне; «Подобрать маскировку» ускорит.") }
        f.best.firstOrNull()?.let { (n, ms, k) -> append("\nЛучший сервер: $n, $ms мс" + if (k > 0) ", ${"%.1f".format(k / 1000.0)} Мбит/с." else ".") }
        if (f.working < 3) append("\nРабочих серверов мало (${f.working}) — обновите подписки или добавьте ещё.")
        append("\nНажмите «Измерить скорость» — скажу точную цифру.")
    }

    private fun broken(f: Facts) = buildString {
        append(if (f.connected) "VPN подключён: ${f.check.ifEmpty { "проверяю…" }}" else "VPN выключен.")
        append("\nРаботают ${f.working} из ${f.servers} серверов.")
        if (f.working == 0) append(if (f.dpiKnown) " История DPI не заменяет рабочий VLESS-сервер; прямой выход не включается." else " Нужна проверка и подбор маскировки.")
        if ((plainRate(f) ?: 1.0) < 0.4) append("\nНизкая доля успеха обычных проб в сети «${f.net}». Это не устанавливает причину: нужны отдельные DNS/TLS/HTTP результаты.")
    }

    private fun servers(f: Facts) = if (f.best.isEmpty()) "Рабочих серверов пока нет — нажмите «Проверить серверы»." else
        "Лучшие сейчас (из ${f.working} рабочих):\n" + f.best.take(5).mapIndexed { i, (n, ms, k) -> "${i + 1}. $n — $ms мс" + if (k > 0) ", ${"%.1f".format(k / 1000.0)} Мбит/с" else "" }.joinToString("\n")

    // ---------- in the app ----------
    fun facts(app: android.content.Context): Facts {
        val st = Store.state.value; val net = Net.key(app)
        val ok = st.servers.filter { st.state(it).works }.sortedBy { st.state(it).score }
        val sel = st.selected.firstOrNull() ?: ok.firstOrNull()
        val s = Tunnel.status.value
        val stats = (st.maskStats[net] ?: st.maskStats[Net.family(net)]).orEmpty()
        return Facts(net, stats, s.state == Tunnel.State.CONNECTED, s.route, s.check, st.servers.size, ok.size,
            ok.take(5).map { Triple(it.name, st.state(it).realMs, st.state(it).kbps) }, st.settings.mode, st.settings.ytDpi[net],
            (st.settings.dpiRemembered[net] ?: st.settings.dpiRemembered[Net.family(net)]) != null, sel?.let { Masks.byId(st.state(it).maskFor(net)) },
            runCatching { PhoneInfo.collect(app) }.getOrNull())
    }

    /** Everything measured, as text for the language model. */
    fun factsText(f: Facts): String = buildString {
        append("Сеть: ${f.net}. Режим: ${f.mode.name}. VPN: ").append(if (f.connected) "подключён, маршрут «${f.route}», проверка: ${f.check}" else "выключен").append('\n')
        append(servers(f)).append('\n')
        append(insights(f)).append('\n')
        append("YouTube: ").append(youtube(f)).append('\n')
        f.selectedMask?.let { append("Маска лучшего сервера: ${it.title}" + if (Masks.cost(it) >= 2) " (тяжёлая)\n" else "\n") }
        f.phone?.let { append('\n').append(it.text()); it.problems().takeIf { p -> p.isNotEmpty() }?.let { p -> append(" Мешает: ").append(p.joinToString(" ")) } }
    }

    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)
    /** Messages from the app itself (AppWatch). */
    fun note(t: String) { scope.launch { post(Msg(false, t)) } }

    private fun post(m: Msg) { messages.value = (messages.value + m).takeLast(80) }

    @Volatile private var appRef: android.content.Context? = null

    fun send(app: android.content.Context, text: String) {
        appRef = app.applicationContext
        val t = text.trim(); if (t.isEmpty()) return
        if (t.startsWith("!")) { run(app, t); return }
        post(Msg(true, t))
        val a = answer(t, facts(app))
        post(a)
        if (a.auto) { run(app, a.buttons.first().cmd, quiet = true); return }
        // a site in the question: check right away (one tap less)
        a.buttons.firstOrNull { it.cmd.startsWith("!site ") }?.let { run(app, it.cmd, quiet = true) }
    }

    /** Commands of the buttons; results come back as messages. */
    fun run(app: android.content.Context, cmd: String, quiet: Boolean = false) {
        // Also intercept stale buttons saved before this version. Only local sensor advice.
        AssistantDeviceCommands.execute(cmd) {
            DeviceCoach.sample(app)
            DeviceCoach.advice.value.map { it.text }
        }?.let { post(Msg(false,it)); return }
        when {
            cmd.startsWith("!site ") -> {
                val host = cmd.removePrefix("!site ")
                if (!quiet) post(Msg(true, "Проверь $host"))
                Actions.checkSite(host)
                scope.launch { delay(pollMs(app, 300)); while (Actions.siteCheck.value.running) delay(pollMs(app, 300)); Actions.siteCheck.value.let { r ->
                    post(Msg(false, r.verdict + if (r.details.isNotEmpty()) "\n" + r.details else ""))
                    // the fix is obvious (e.g. a Russian ticket site that refuses foreign addresses → always direct): apply it right away
                    if (r.suggest.isNotEmpty() && r.host.isNotEmpty()) {
                        Actions.routeSite(r.host, r.suggest); reconnect(app)
                        post(Msg(false, "Запомнил: ${r.host} теперь всегда " + (if (r.suggest == "vpn") "через VPN" else "напрямую") + " — переподключаюсь без разрыва. Отменить: Настройки → «Сайт не открывается?»."))
                    } } }
            }
            cmd == "!yt" -> job(app, if (quiet) null else "Ускорь YouTube") { Actions.boostYoutube() }
            cmd == "!lighten" -> job(app, if (quiet) null else "Облегчи маски") { Actions.lighten() }
            cmd == "!nextmask" -> {
                if (!quiet) post(Msg(true, "Смени маску"))
                val sel = Store.state.value.selected
                if (sel.isNotEmpty() && Actions.nextMasks(sel)) { reconnect(app); post(Msg(false, "Маска сменена" + if (Tunnel.socks != null) " — переподключаюсь." else ".")) }
                else post(Msg(false, "Запасных масок нет — подберу новые.", listOf(Btn("Подобрать маскировку", "!masks"))))
            }
            cmd == "!dice" -> {
                if (!quiet) post(Msg(true, "Бросить кости"))
                val sel = Store.state.value.selected
                val rolled = if (sel.isEmpty()) 0 else Actions.rollDice(sel)
                if (rolled > 0) { reconnect(app); post(Msg(false, "Кости брошены: случайная маска на " + rolled + " сервер(а/ов)." + if (Tunnel.socks != null) " Переподключаюсь." else " Нажмите «Подключить».")) }
                else post(Msg(false, "Нечего бросать — нет подходящих масок.", listOf(Btn("Подобрать маскировку", "!masks"))))
            }
            cmd == "!auto" -> { Store.update { it.copy(settings = it.settings.copy(mode = Mode.AUTO)) }; reconnect(app); post(Msg(false, "Режим «Авто» включён" + if (Tunnel.socks != null) " — переподключаюсь." else ". Нажмите «Подключить».")) }
            cmd == "!connect" -> {
                if (android.net.VpnService.prepare(app) == null) { com.vlesscardvpn.vpn.TunnelService.start(app); post(Msg(false, "Подключаюсь…")) }
                else post(Msg(false, "Нажмите «Подключить» на главной один раз — Android спросит разрешение на VPN, дальше смогу сам."))
            }
            cmd == "!disconnect" -> { com.vlesscardvpn.vpn.TunnelService.stop(app); post(Msg(false, "VPN отключён.")) }
            cmd.startsWith("!set ") -> {
                val (key, v) = cmd.removePrefix("!set ").split(" ").let { it[0] to (it.getOrNull(1) == "on") }
                Store.update { s -> s.copy(settings = when (key) {
                    "blockAds" -> s.settings.copy(blockAds = v)
                    "blockQuic" -> s.settings.copy(blockQuic = v)
                    "blockStun" -> s.settings.copy(blockStun = v)
                    "gps" -> s.settings.copy(gpsSpoof = v)
                    "torRouting", "torAll" -> s.settings.copy(torAll = v, torRouting = false, torDirect = false)
                    "torAuto" -> s.settings.copy(torAuto = v)
                    "torDirect" -> s.settings.copy(torDirect = v)
                    "warpChain" -> s.settings.copy(warpChain = v)
                    "autopilot" -> s.settings.copy(autopilot = v)
                    "appAware" -> s.settings.copy(appAware = v)
                    else -> s.settings.copy(turbo = v)
                }) }
                reconnect(app)
                val message = when (key) {
                    "torDirect" -> "Tor без VLESS отключён; используйте Tor через VLESS."
                    "blockStun" -> "Фильтрация STUN отключена, чтобы не прерывать звонки."
                    "blockQuic" -> "QUIC-фильтрация отключена; UDP остаётся внутри VLESS."
                    "torRouting", "torAll" -> "Tor через VLESS " + if (v) "включён." else "выключен."
                    else -> (when (key) { "blockAds" -> "Блокировка рекламы"; "gps" -> "Подмена GPS"; "warpChain" -> "WARP через сервер"; "autopilot" -> "Автопилот"; "appAware" -> "Подстройка под приложения"; "torAuto" -> "Tor в Авто"; else -> "Ускорение телефона" }) + if (v) " включена." else " выключена."
                }
                post(Msg(false, message))
                if (v && key == "autopilot") { Actions.boostYoutube(); post(Msg(false, "Начал улучшать соединение — результат напишу здесь.")) }
                if (v && key == "gps") post(Msg(false, "Подмена GPS работает, пока включён VPN: телефон «окажется» в столице страны сервера. Нужно один раз разрешить: Параметры разработчика → «Приложение для фиктивных местоположений» → VLESS Card." +
                    GpsMock.state.value.let { if (it.isNotEmpty()) "\nСейчас: $it" else "" }, listOf(Btn("Открыть параметры разработчика", "!devsettings"))))
                if (v && key == "appAware" && !AppWatch.hasAccess(app)) post(Msg(false, "Чтобы видеть, какое приложение открыто, нужен «Доступ к истории использования» для VLESS Card.", listOf(Btn("Разрешить доступ", "!usage"))))
            }
            cmd == "!warp" -> { Store.update { it.copy(settings = it.settings.copy(warpChain = true)) }; job(app, null) { Actions.setupWarp() } }
            cmd == "!diag" -> scope.launch {
                post(Msg(false, "Диагностирую… (~15 с)"))
                val r = Diagnose.report(Store.state.value.selected, Tunnel.socks?.port) + "\n" + Brain.report()
                post(Msg(false, r, if (r.contains("SNI") || r.contains("белые списки")) listOf(Btn("Подобрать маскировку", "!masks")) else emptyList()))
            }
            cmd == "!revive" -> job(app, null) { Actions.revive() }
            cmd == "!wl" -> scope.launch {
                val r = Whitelist.check()
                post(Msg(false, Whitelist.report(r), if (r.verdict == Whitelist.Verdict.WHITELIST) listOf(Btn("Подобрать маскировку", "!masks")) else emptyList()))
            }
            cmd == "!devsettings" -> { GpsMock.openDevSettings(app); post(Msg(false, "Если пункта нет — включите режим разработчика: О телефоне → 7 раз нажать «Номер сборки».")) }
            cmd == "!usage" -> { AppWatch.openAccess(app); post(Msg(false, "Найдите VLESS Card и включите доступ.")) }
            cmd == "!battery" -> runCatching {
                app.startActivity(android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                post(Msg(false, "Открыл настройки: найдите VLESS Card → «Не оптимизировать» / «Без ограничений»."))
            }
            cmd == "!speed" -> {
                post(Msg(true, "Измерь скорость")); Actions.speedTest()
                scope.launch { delay(pollMs(app, 300)); while (Actions.speed.value.running) delay(pollMs(app, 300)); post(Msg(false, Actions.speed.value.text)) }
            }
            cmd == "!masks" || cmd == "!test" -> {
                if (Actions.progress.value.running) { post(Msg(false, "Сейчас уже идёт «${Actions.progress.value.title}» — дождитесь, и я покажу результат.")); return }
                val st = Store.state.value
                if (cmd == "!masks") {
                    val list = st.selected.ifEmpty { st.servers.filter { st.state(it).tcpMs > 0 }.sortedBy { st.state(it).tcpMs }.take(8) }
                    if (list.isEmpty()) { post(Msg(false, "Нет доступных серверов — сначала «Проверить серверы».", listOf(Btn("Проверить серверы", "!test")))); return }
                    post(Msg(true, "Подбери маскировку")); Actions.findMasks(list)
                } else { post(Msg(true, "Проверь серверы")); Actions.testAll() }
                post(Msg(false, "Запустил. Результат появится здесь (и на главном экране)."))
                scope.launch { delay(pollMs(app, 500)); while (Actions.progress.value.running) delay(pollMs(app, 500)); post(Msg(false, Actions.progress.value.message.ifEmpty { "Готово." }, listOf(Btn("Что режут в моей сети?", "что режут")))) }
            }
            else -> send(app, cmd.removePrefix("!"))
        }
    }

    private fun reconnect(app: android.content.Context) { if (Tunnel.socks != null) com.vlesscardvpn.vpn.TunnelService.start(app) }

    /** Starts a long action and posts its result into the chat when it ends. */
    private fun job(app: android.content.Context, userText: String?, start: () -> Unit) {
        if (Actions.progress.value.running) { post(Msg(false, "Сейчас уже идёт «${Actions.progress.value.title}» — дождитесь, и я покажу результат.")); return }
        if (userText != null) post(Msg(true, userText))
        start()
        scope.launch { delay(pollMs(app, 500)); while (Actions.progress.value.running) delay(pollMs(app, 500)); post(Msg(false, Actions.progress.value.message.ifEmpty { "Готово." })) }
    }

    /** Chat progress polls pace at their awake cadence with the screen on; with the screen dark they wait 30 s instead (the result is only read when the screen is back, so the sub-second CPU wakes buy nothing). */
    private fun pollMs(app: android.content.Context, awakeMs: Long): Long =
        runCatching { (app.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager).isInteractive }
            .getOrDefault(true).let { if (it) awakeMs else 30_000L }

}
