package com.vlesscardvpn.field

import android.app.Activity
import android.app.AlertDialog
import android.content.*
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.*
import android.view.*
import android.widget.*
import com.vlesscardvpn.BuildConfig
import com.vlesscardvpn.core.BoundedInput
import kotlinx.coroutines.*

class FieldActivity:Activity() {
    private val ui=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val ink=Color.rgb(10,18,29)
    private val panel=Color.rgb(23,36,52)
    private val mint=Color.rgb(103,238,197)
    private val muted=Color.rgb(170,190,210)
    private lateinit var action:TextView
    private lateinit var status:TextView
    private lateinit var detail:TextView
    private lateinit var route:TextView
    private lateinit var stats:TextView
    private lateinit var tg:Switch
    private val controls=mutableListOf<View>()
    private var busy=""
    private var error=""
    private var queued=false
    private var loading=true
    private fun dp(i:Int)=(i*resources.displayMetrics.density).toInt()
    private fun fill(c:Int,r:Int)=GradientDrawable().apply { setColor(c); cornerRadius=dp(r).toFloat() }
    private fun LinearLayout.label(s:String,size:Int,color:Int=Color.WHITE,gap:Int=10)=
        TextView(context).also {
            it.text=s
            it.textSize=size.toFloat()
            it.setTextColor(color)
            it.setLineSpacing(dp(2).toFloat(),1f)
            addView(it,LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(gap) })
        }
    private fun LinearLayout.button(s:String,run:()->Unit)=label(s,16,mint).apply {
        gravity=Gravity.CENTER
        minHeight=dp(50)
        setPadding(dp(8),dp(10),dp(8),dp(10))
        background=fill(panel,16)
        isFocusable=true
        setOnClickListener { run() }
    }

    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor=ink
        window.navigationBarColor=ink
        val prefs=getSharedPreferences("field",MODE_PRIVATE)
        val column=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            setPadding(dp(20),dp(16),dp(20),dp(36))
            label("VLESS CARD     /     3.0 PREVIEW",13,mint).letterSpacing=.11f
            status=label("",30,Color.WHITE,26).apply { accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE }
            detail=label("",15,muted)
            action=button("Подключить") { toggle() }.apply {
                minHeight=dp(68)
                textSize=20f
                (layoutParams as LinearLayout.LayoutParams).topMargin=dp(24)
            }
            route=label("",16,Color.WHITE,22).apply {
                background=fill(panel,20)
                setPadding(dp(18),dp(18),dp(18),dp(18))
                setLineSpacing(dp(6).toFloat(),1f)
            }
            label("СТАБИЛЬНОСТЬ",12,mint,26).letterSpacing=.12f
            stats=label("",15,muted)
            button("Скопировать без адресов") {
                val s=FieldState.flow.value
                val report=listOf("VLESS Card 3.0",s.search?.text().orEmpty(),stats.text).joinToString("\n")
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("VPN",report))
                Toast.makeText(context,"Сводка скопирована",Toast.LENGTH_SHORT).show()
            }
            label("НАСТРОЙКИ",12,mint,26).letterSpacing=.12f
            tg=Switch(context).apply {
                text="Проверять Telegram"
                isChecked=prefs.getBoolean("tg",false)
                minHeight=dp(52)
                setOnCheckedChangeListener { _,v -> prefs.edit().putBoolean("tg",v).apply() }
            }
            addView(tg,LinearLayout.LayoutParams(-1,-2))
            controls.add(tg)
            controls.add(button("Обновить полный список") { consent(false) })
            controls.add(button("Импорт из файла") {
                try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE),2) }
                catch (_:Exception) { fail("Не удалось открыть выбор файла") }
            })
            controls.add(button("Удалить список и историю") {
                AlertDialog.Builder(context).setMessage("Удалить узлы, историю и результаты проверок?")
                    .setNegativeButton("Отмена",null).setPositiveButton("Удалить") { _,_ ->
                        work("Удаление",false) {
                            FieldStore.forget(applicationContext)
                            FieldState.flow.value=FieldState()
                            null
                        }
                    }.show()
            })
            label("Адрес первого узла виден сети. Страна определяется по двум базам IP. Владельцы публичных серверов могут видеть метаданные соединений. Список хранится на устройстве в зашифрованном виде.",14,muted,22)
        }
        setContentView(ScrollView(this).apply { setBackgroundColor(ink); addView(column) })
        ui.launch { FieldState.flow.collect { render() } }
        work("Читаем список",false) {
            val file=if(BuildConfig.DEBUG) filesDir.resolve("fixture-field.txt") else null
            if(file!=null && file.exists()) FieldStore.import(applicationContext,file.readText())
            else FieldStore.load(applicationContext)
        }
    }

    private fun render() {
        val s=FieldState.flow.value
        val c=FieldStore.catalog
        status.text=when {
            s.degraded -> "Связь нестабильна"
            s.live -> "Подключено"
            s.running -> "Поиск маршрута"
            busy.isNotEmpty() -> busy
            else -> "VPN выключен"
        }
        detail.text=when {
            s.running -> listOf(s.line,s.notice,s.search?.text().orEmpty()).filter { it.isNotBlank() }.joinToString("\n")
            error.isNotEmpty() -> error
            busy.isNotEmpty() -> if(queued) "Подключимся после загрузки" else "Подготовка маршрутов"
            s.line!="VPN выключен" -> s.line
            c==null -> "При первом запуске понадобится список серверов с GitHub."
            else -> "Список на устройстве. Проверим связь перед подключением."
        }
        action.text=when {
            s.live -> "Отключить"
            s.running || queued -> "Отмена"
            busy.isNotEmpty() && !loading -> "Подождите"
            else -> "Подключить"
        }
        action.isEnabled=s.running || loading || busy.isEmpty()
        action.background=fill(if(s.running) panel else mint,32)
        action.setTextColor(if(s.running) mint else ink)
        route.text=listOf("Вход RU     →     Выход за рубежом",
            if(c==null) "Список ещё не загружен" else "Входы  ${c.entries.size}     Выходы  ${c.exits.size}",
            if(s.live) "В резерве  ${s.backups}" else "",s.rhythm).filter { it.isNotBlank() }.joinToString("\n")
        stats.text=s.reports.values.joinToString("\n\n") { it.text() }.ifEmpty {
            "После подключения пройдут пять проверок HTTPS и DNS. Результаты для Wi-Fi и мобильной сети сохраняются отдельно до закрытия процесса."
        }
        controls.forEach { it.isEnabled=!s.running && busy.isEmpty(); it.alpha=if(it.isEnabled) 1f else .5f }
    }
    private fun fail(msg:String) { error=msg; render() }
    private fun toggle() {
        when {
            FieldState.flow.value.running -> startService(Intent(this,FieldVpn::class.java).setAction("stop"))
            loading -> { queued=!queued; render() }
            FieldStore.catalog==null -> consent(true)
            else -> connect()
        }
    }
    private fun consent(start:Boolean) {
        val dialog=AlertDialog.Builder(this).setTitle("Получить список с GitHub?")
            .setMessage("Загрузка идёт до запуска VPN. GitHub увидит ваш IP. Узлы предоставлены третьими лицами. Проверки обращаются к внешним сервисам через маршрут.")
            .setNegativeButton("Отмена",null).setPositiveButton(if(start) "Продолжить" else "Обновить") { _,_ ->
                work("Загружаем список",start) { FieldStore.download(applicationContext,full=!start) }
            }.show()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isAllCaps=false
    }
    private fun work(stage:String,start:Boolean,read:suspend ()->FieldCatalog?) {
        if(busy.isNotEmpty()) return
        busy=stage
        error=""
        render()
        ui.launch {
            try {
                val c=withContext(Dispatchers.IO) { read() }
                if(BuildConfig.DEBUG) android.util.Log.i("FieldTest","catalog entries=${c?.entries?.size} exits=${c?.exits?.size}")
                if(c!=null && !c.ready) error="Недостаточно подходящих узлов. Обновите полный список."
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { error="Список недоступен. Проверьте сеть или импортируйте файл." }
            loading=false
            busy=""
            val go=queued || start
            queued=false
            render()
            if(go && error.isEmpty() && !FieldState.flow.value.running) toggle()
        }
    }
    private fun connect() {
        try {
            val prompt=VpnService.prepare(this)
            if(prompt!=null) startActivityForResult(prompt,1) else launchVpn()
        } catch (_:Exception) { fail("VPN недоступен. Проверьте настройки Android.") }
    }
    private fun launchVpn() {
        val intent=Intent(this,FieldVpn::class.java).putExtra("telegram",tg.isChecked)
        try { if(Build.VERSION.SDK_INT>=26) startForegroundService(intent) else startService(intent) }
        catch (_:Exception) { fail("Android не разрешил запуск VPN") }
    }
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(resultCode!=RESULT_OK) return
        if(requestCode==1) launchVpn()
        if(requestCode==2) data?.data?.let { uri ->
            work("Импорт списка",false) {
                require(uri.scheme=="content")
                val bytes=requireNotNull(contentResolver.openInputStream(uri)).use { BoundedInput.read(it,16*1024*1024) }
                FieldStore.import(applicationContext,bytes.toString(Charsets.UTF_8))
            }
        }
    }
    override fun onDestroy() { ui.cancel(); super.onDestroy() }
}
