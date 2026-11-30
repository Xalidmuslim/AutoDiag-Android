package autodiag.app

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import autodiag.*
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var socket: BluetoothSocket? = null
    private var trace: TraceExchange? = null // worker thread only
    private var traceLines by mutableStateOf<List<String>>(emptyList())
    private var adapterInfo by mutableStateOf("Не определена")
    private var protocolInfo by mutableStateOf("Не определён")
    private var session: Session? = null // worker thread only
    private var pids: List<Pid> = emptyList() // worker thread only
    private var liveReader: LiveReader<Pid>? = null // worker thread only
    private var canMonitor by mutableStateOf(false)
    private var availablePids by mutableStateOf<List<Pid>>(emptyList())
    private var pollMode by mutableStateOf(PollMode.PRIORITY)
    private var selectedPid by mutableStateOf<Pid?>(null)
    private var responseMs by mutableStateOf<Map<Pid,Long>>(emptyMap())
    private var busy by mutableStateOf(false)
    private var connected by mutableStateOf(false)
    private var status by mutableStateOf("Сопрягите ELM327 в настройках Bluetooth")
    private var devices by mutableStateOf<List<BluetoothDevice>>(emptyList())
    private var values by mutableStateOf<Map<Pid,String>>(emptyMap())
    private var series by mutableStateOf<Map<Pid,List<Sample>>>(emptyMap())
    private val histories = mutableMapOf<Pid,SampleHistory>()
    private var live by mutableStateOf(false)
    private var lastRead by mutableStateOf("Нет измерений")
    private val mainHandler = Handler(Looper.getMainLooper())
    private val poll = Runnable { if(live && connected && !busy) readLiveSample() }
    private fun stopLive() {
        if(live) status="Мониторинг остановлен"
        live=false
        mainHandler.removeCallbacks(poll)
    }
    private fun resetSamples() {
        histories.clear(); series=emptyMap(); values=emptyMap(); responseMs=emptyMap(); lastRead="Нет измерений"
    }
    private fun startLive() {
        if(!connected || busy || live || !canMonitor) return
        val plan=pollingPlan(availablePids,pollMode,selectedPid)
        resetSamples()
        live=true
        status="Потоковый мониторинг"
        readLiveSample(plan)
    }
    private var codes by mutableStateOf("Не считаны")
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed -> if(allowed) refresh() else status="Доступ Bluetooth не предоставлен" }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme=darkColorScheme(primary=Color(0xFF80D9BE), background=Color(0xFF101416), surface=Color(0xFF101416), surfaceVariant=Color(0xFF20282B))) { Surface(Modifier.fillMaxSize()) { Screen() } } }
    }
    private fun refresh() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.BLUETOOTH_CONNECT); return
        }
        try {
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            if(adapter == null || !adapter.isEnabled) { status="Включите Bluetooth"; devices=emptyList(); return }
            devices=adapter.bondedDevices.toList().sortedBy { it.name ?: it.address }
            status=if(devices.isEmpty()) "Нет сопряжённых устройств" else "Выберите ELM327"
        } catch(e: Exception) { status=e.message ?: "Ошибка Bluetooth" }
    }
    private fun timed(s: BluetoothSocket, seconds: Long, action: () -> Unit) {
        val timeout=watchdog.schedule({ runCatching { s.close() } },seconds,TimeUnit.SECONDS)
        try { action() } finally { timeout.cancel(false) }
    }
    private fun request(s: BluetoothSocket, command: String): String {
        val result=StringBuilder()
        timed(s, 12) {
            s.outputStream.write((command+"\r").toByteArray(Charsets.US_ASCII)); s.outputStream.flush()
            while (result.length < 8192) {
                val byte=s.inputStream.read(); if(byte<0) throw IOException("Соединение закрыто")
                result.append(byte.toChar()); if(byte==62) break
            }
            if(!result.endsWith(">")) throw IOException("Ответ без завершающего символа")
        }
        return result.toString()
    }
    private fun work(readingCodes: Boolean = false, action: () -> Unit) {
        if(busy) return
        busy=true
        worker.execute {
            try { action() } catch(e: Exception) {
                runCatching { socket?.close() }; socket=null; session=null; pids=emptyList(); liveReader=null
                runOnUiThread {
                    connected=false; canMonitor=false; availablePids=emptyList(); selectedPid=null; stopLive(); resetSamples()
                    val detail=e.message ?: "Ошибка соединения"
                    codes=if(readingCodes) "Не удалось считать ошибки: $detail" else "Не считаны"
                    status=if(readingCodes) "Чтение ошибок не выполнено" else detail
                }
            } finally {
                val log = trace?.snapshot().orEmpty()
                val identity = trace?.identity ?: "Не определена"
                val protocol = trace?.protocol ?: "Не определён"
                runOnUiThread {
                    traceLines=log; adapterInfo=identity; protocolInfo=protocol; busy=false
                    if(live && connected) { mainHandler.removeCallbacks(poll); mainHandler.postDelayed(poll,if(pollMode==PollMode.ALL) 50L else 10L) }
                }
            }
        }
    }
    private fun connect(device: BluetoothDevice) = work {
        trace=null
        runOnUiThread { status="Подключение…"; stopLive(); resetSamples(); codes="Не считаны"; traceLines=emptyList(); adapterInfo="Не определена"; protocolInfo="Не определён" }
        val s=device.createRfcommSocketToServiceRecord(UUID.fromString("00001101-0000-1000-8000-00805F9B34FB"))
        socket=s; timed(s,15) { s.connect() }
        val logged=TraceExchange(Exchange { request(s,it) }); trace=logged
        val current=Session(logged); val supported=current.initialize()
        pids=Pid.entries.filter { it.id in supported }; session=current
        liveReader=if(pids.isEmpty()) null else LiveReader(pids)
        val confirmed=pids.toList()
        runOnUiThread {
            connected=true; canMonitor=confirmed.isNotEmpty(); availablePids=confirmed
            selectedPid=Pid.RPM.takeIf { it in confirmed } ?: confirmed.firstOrNull()
            status="ЭБУ подключён • ${confirmed.size} параметров"
        }
    }
    private fun readValues() = work {
        val current=checkNotNull(session)
        runOnUiThread { status="Чтение параметров…" }
        val snapshot=linkedMapOf<Pid,Sample>()
        for (pid in pids) {
            val value=current.read(pid)
            snapshot[pid]=Sample(SystemClock.elapsedRealtime(),value)
        }
        runOnUiThread {
            for ((pid,sample) in snapshot) {
                histories.getOrPut(pid) { SampleHistory() }.append(sample.millis,sample.value)
            }
            series=histories.mapValues { it.value.snapshot() }
            values=snapshot.mapValues { (pid,sample) -> "%.1f %s".format(sample.value,pid.unit) }
            lastRead=java.text.DateFormat.getTimeInstance().format(java.util.Date())
            status=if(live) "Мониторинг • цикл завершён" else "Снимок параметров получен"
        }
    }
    private fun readLiveSample(plan: List<Pid>? = null) = work {
        val current=checkNotNull(session)
        if(plan!=null) liveReader=LiveReader(plan,allowRepeats=true)
        val started=SystemClock.elapsedRealtime()
        checkNotNull(liveReader).step({ pid -> current.read(pid) }, { SystemClock.elapsedRealtime() }) { pid,sample ->
            runOnUiThread {
                histories.getOrPut(pid) { SampleHistory() }.append(sample.millis,sample.value)
                series=series+(pid to histories.getValue(pid).snapshot())
                responseMs=responseMs+(pid to (sample.millis-started).coerceAtLeast(0L))
                values=values+(pid to "%.1f %s".format(sample.value,pid.unit))
                lastRead=java.text.DateFormat.getTimeInstance().format(java.util.Date())
                status=if(live) "Потоковый мониторинг" else "Мониторинг остановлен"
            }
        }
    }
    private fun readCodes() = work(readingCodes=true) {
        runOnUiThread { codes="Запрашиваем сохранённые коды (03)…"; status="Чтение ошибок…" }
        val found=checkNotNull(session).storedCodes()
        runOnUiThread {
            codes=if(found.isEmpty()) "Сохранённых кодов OBD-II в ответе ЭБУ нет" else "Получено кодов: ${found.size}\n"+found.joinToString("\n")
            status="Чтение ошибок завершено"
        }
    }
    private fun disconnect() = work {
        runCatching { socket?.close() }; socket=null; session=null; pids=emptyList(); liveReader=null
        runOnUiThread { connected=false; canMonitor=false; availablePids=emptyList(); selectedPid=null; stopLive(); resetSamples(); codes="Не считаны"; status="Отключено" }
    }
    override fun onStop() { stopLive(); super.onStop() }
    override fun onDestroy() { stopLive(); runCatching { socket?.close() }; worker.shutdownNow(); watchdog.shutdownNow(); super.onDestroy() }
    @Composable private fun Screen() {
        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("AutoDiag",style=MaterialTheme.typography.headlineLarge)
            Text("OBD-II • прототип 0.2.2 • только чтение",style=MaterialTheme.typography.labelLarge)
            Text(status)
            if(!connected) {
                Button(onClick={refresh()},enabled=!busy) { Text("Сопряжённые устройства") }
                devices.forEach { device -> OutlinedButton(onClick={connect(device)},enabled=!busy,modifier=Modifier.fillMaxWidth()) { Text(device.name ?: device.address) } }
            } else {
                if(canMonitor) PollControls()
                Button(onClick={if(live) stopLive() else startLive()},enabled=live || (!busy && canMonitor),modifier=Modifier.fillMaxWidth()) { Text(if(live) "Остановить мониторинг" else "Запустить мониторинг") }
                OutlinedButton(onClick={readValues()},enabled=!busy && !live,modifier=Modifier.fillMaxWidth()) { Text("Считать параметры") }
                OutlinedButton(onClick={readCodes()},enabled=!busy && !live,modifier=Modifier.fillMaxWidth()) { Text("Считать ошибки") }
                TextButton(onClick={disconnect()},enabled=!busy && !live) { Text("Отключить") }
            }
            if(busy && !live) LinearProgressIndicator(Modifier.fillMaxWidth())
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text("Сохранённые ошибки OBD-II",style=MaterialTheme.typography.titleLarge)
                    SelectionContainer { Text(codes) }
                    Text("Только Mode 03; отсутствие кодов не гарантирует исправность автомобиля.",style=MaterialTheme.typography.bodySmall)
                }
            }
            Text("Параметры",style=MaterialTheme.typography.titleLarge)
            Text("Последний замер: $lastRead",style=MaterialTheme.typography.bodySmall)
            if(values.isEmpty()) Text("Нет данных")
            values.entries.toList().chunked(2).forEach { pair ->
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    pair.forEach { (pid,value) ->
                        Card(Modifier.weight(1f),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceVariant)) {
                            Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                                Text(pid.label,style=MaterialTheme.typography.labelLarge)
                                Text(value,style=MaterialTheme.typography.titleLarge)
                                val points=series[pid].orEmpty()
                                if(points.size>1) Sparkline(points)
                                val rate=if(live) sampleRateHz(points) else null
                                Text(if(rate!=null) "%.1f Гц • %d замеров".format(rate,points.size) else if(points.size>1) "Замеров: ${points.size}" else "Один замер",style=MaterialTheme.typography.bodySmall)
                                responseMs[pid]?.let { Text("Ответ: $it мс",style=MaterialTheme.typography.bodySmall) }
                            }
                        }
                    }
                    if(pair.size==1) Spacer(Modifier.weight(1f))
                }
            }
            Text("Адаптер",style=MaterialTheme.typography.titleLarge)
            Text("Заявленная версия: $adapterInfo")
            Text("Код протокола: $protocolInfo")
            var showLog by remember { mutableStateOf(false) }
            TextButton(onClick={showLog=!showLog}) { Text(if(showLog) "Скрыть журнал" else "Показать журнал обмена") }
            if(showLog) SelectionContainer { Text(if(traceLines.isEmpty()) "Нет обмена" else traceLines.joinToString("\n"),style=MaterialTheme.typography.bodySmall) }

            Text("Проверяйте на стоящем автомобиле. Нет данных не означает отсутствие неисправностей.",style=MaterialTheme.typography.bodySmall)
        }
    }
    @Composable private fun PollControls() {
        Text("Режим опроса",style=MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
            listOf(PollMode.PRIORITY to "Быстрый",PollMode.ALL to "Все",PollMode.SINGLE to "Один").forEach { (mode,label) ->
                FilterChip(selected=pollMode==mode,onClick={pollMode=mode},enabled=!live && !busy,label={Text(label)})
            }
        }
        if(pollMode==PollMode.SINGLE) {
            var expanded by remember { mutableStateOf(false) }
            Box {
                OutlinedButton(onClick={expanded=true},enabled=!live && !busy) {
                    Text(selectedPid?.label ?: "Выбрать датчик")
                }
                DropdownMenu(expanded=expanded,onDismissRequest={expanded=false}) {
                    availablePids.forEach { pid ->
                        DropdownMenuItem(text={Text(pid.label)},onClick={selectedPid=pid; expanded=false})
                    }
                }
            }
        }
        Text(when(pollMode) {
            PollMode.PRIORITY -> "Обороты, дроссель и давление чаще; остальные реже."
            PollMode.ALL -> "Все поддерживаемые параметры по очереди."
            PollMode.SINGLE -> "Только выбранный датчик на максимальной доступной частоте."
        },style=MaterialTheme.typography.bodySmall)
    }
    @Composable private fun Sparkline(points: List<Sample>) {
        val color=MaterialTheme.colorScheme.primary
        Canvas(Modifier.fillMaxWidth().height(42.dp)) {
            val min=points.minOf { it.value }
            val max=points.maxOf { it.value }
            val t0=points.first().millis
            val span=(points.last().millis-t0).coerceAtLeast(1)
            val path=Path()
            points.forEachIndexed { index,sample ->
                val x=(sample.millis-t0).toFloat()/span.toFloat()*size.width
                val y=if(max==min) size.height/2 else size.height*(1f-((sample.value-min)/(max-min)).toFloat())
                if(index==0) path.moveTo(x,y) else path.lineTo(x,y)
                if(index==points.lastIndex) drawCircle(color,2.dp.toPx(),Offset(x,y))
            }
            drawPath(path,color,style=Stroke(width=2.dp.toPx()))
        }
    }
}
