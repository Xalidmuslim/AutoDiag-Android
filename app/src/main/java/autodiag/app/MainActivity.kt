package autodiag.app

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
    private var busy by mutableStateOf(false)
    private var connected by mutableStateOf(false)
    private var status by mutableStateOf("Сопрягите ELM327 в настройках Bluetooth")
    private var devices by mutableStateOf<List<BluetoothDevice>>(emptyList())
    private var values by mutableStateOf<Map<Pid,String>>(emptyMap())
    private var codes by mutableStateOf("Не считаны")
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed -> if(allowed) refresh() else status="Доступ Bluetooth не предоставлен" }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme=darkColorScheme()) { Surface(Modifier.fillMaxSize()) { Screen() } } }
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
                runCatching { socket?.close() }; socket=null; session=null; pids=emptyList()
                runOnUiThread {
                    connected=false; values=emptyMap()
                    val detail=e.message ?: "Ошибка соединения"
                    codes=if(readingCodes) "Не удалось считать ошибки: $detail" else "Не считаны"
                    status=if(readingCodes) "Чтение ошибок не выполнено" else detail
                }
            } finally {
                val log = trace?.snapshot().orEmpty()
                val identity = trace?.identity ?: "Не определена"
                val protocol = trace?.protocol ?: "Не определён"
                runOnUiThread { traceLines=log; adapterInfo=identity; protocolInfo=protocol; busy=false }
            }
        }
    }
    private fun connect(device: BluetoothDevice) = work {
        trace=null
        runOnUiThread { status="Подключение…"; values=emptyMap(); codes="Не считаны"; traceLines=emptyList(); adapterInfo="Не определена"; protocolInfo="Не определён" }
        val s=device.createRfcommSocketToServiceRecord(UUID.fromString("00001101-0000-1000-8000-00805F9B34FB"))
        socket=s; timed(s,15) { s.connect() }
        val logged=TraceExchange(Exchange { request(s,it) }); trace=logged
        val current=Session(logged); val supported=current.initialize()
        pids=Pid.entries.filter { it.id in supported }; session=current
        runOnUiThread { connected=true; status="ЭБУ подключён • ${pids.size} параметров" }
    }
    private fun readValues() = work {
        val current=checkNotNull(session)
        runOnUiThread { values=emptyMap(); status="Чтение параметров…" }
        val snapshot=linkedMapOf<Pid,String>()
        for (pid in pids) { snapshot[pid]="%.1f %s".format(current.read(pid),pid.unit) }
        runOnUiThread { values=snapshot; status="Снимок параметров получен" }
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
        runCatching { socket?.close() }; socket=null; session=null; pids=emptyList()
        runOnUiThread { connected=false; values=emptyMap(); codes="Не считаны"; status="Отключено" }
    }
    override fun onDestroy() { runCatching { socket?.close() }; worker.shutdownNow(); watchdog.shutdownNow(); super.onDestroy() }
    @Composable private fun Screen() {
        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("AutoDiag",style=MaterialTheme.typography.headlineLarge)
            Text("OBD-II • прототип 0.1.4 • только чтение",style=MaterialTheme.typography.labelLarge)
            Text(status)
            if(!connected) {
                Button(onClick={refresh()},enabled=!busy) { Text("Сопряжённые устройства") }
                devices.forEach { device -> OutlinedButton(onClick={connect(device)},enabled=!busy,modifier=Modifier.fillMaxWidth()) { Text(device.name ?: device.address) } }
            } else {
                Button(onClick={readValues()},enabled=!busy,modifier=Modifier.fillMaxWidth()) { Text("Считать параметры") }
                OutlinedButton(onClick={readCodes()},enabled=!busy,modifier=Modifier.fillMaxWidth()) { Text("Считать ошибки") }
                TextButton(onClick={disconnect()},enabled=!busy) { Text("Отключить") }
            }
            if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text("Сохранённые ошибки OBD-II",style=MaterialTheme.typography.titleLarge)
                    SelectionContainer { Text(codes) }
                    Text("Только Mode 03; отсутствие кодов не гарантирует исправность автомобиля.",style=MaterialTheme.typography.bodySmall)
                }
            }
            Text("Адаптер",style=MaterialTheme.typography.titleLarge)
            Text("Заявленная версия: $adapterInfo")
            Text("Код протокола: $protocolInfo")
            Text("Журнал последней сессии",style=MaterialTheme.typography.titleMedium)
            SelectionContainer { Text(if(traceLines.isEmpty()) "Нет обмена" else traceLines.joinToString("\n"),style=MaterialTheme.typography.bodySmall) }
            Text("Параметры",style=MaterialTheme.typography.titleLarge)
            if(values.isEmpty()) Text("Нет данных")
            values.forEach { (pid,value) -> Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp)) { Text(pid.label); Text(value,style=MaterialTheme.typography.headlineSmall) } } }
            Text("Проверяйте на стоящем автомобиле. Нет данных не означает отсутствие неисправностей.",style=MaterialTheme.typography.bodySmall)
        }
    }
}
