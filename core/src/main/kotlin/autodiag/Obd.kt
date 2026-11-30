package autodiag

fun interface Exchange { fun request(command: String): String }

enum class Pid(val id: Int, val bytes: Int, val label: String, val unit: String) {
    COOLANT(5,1,"Температура ОЖ","°C"), SHORT_TRIM(6,1,"Краткосрочная коррекция","%"), LONG_TRIM(7,1,"Долгосрочная коррекция","%"), MAP(11,1,"Давление во впуске","кПа"), RPM(12,2,"Обороты","об/мин"), SPEED(13,1,"Скорость","км/ч"), INTAKE(15,1,"Температура воздуха","°C"), MAF(16,2,"Расход воздуха","г/с"), THROTTLE(17,1,"Дроссель","%"), VOLTAGE(66,2,"Напряжение блока","В");
    val command get() = "01%02X".format(id)
}
object Obd {
    private fun payload(raw: String, command: String, prefix: String): List<Int> {
        require(raw.trimEnd().endsWith('>')) { "Неполный ответ адаптера" }
        val lines = raw.replace(">", "").lineSequence().map { it.trim().uppercase() }.filter { it.isNotEmpty() }.map { it.replace(Regex("\\s+"), "") }.filter { it != command && it != "SEARCHING..." }.toList()
        require(lines.size == 1) { "Несколько ответов ЭБУ или неподдерживаемый формат" }
        val line = lines.single()
        require(line.startsWith(prefix) && line.length % 2 == 0 && line.matches(Regex("[0-9A-F]+"))) { "Нет корректного ответа: $line" }
        return line.chunked(2).map { it.toInt(16) }
    }
    fun decode(pid: Pid, raw: String): Double {
        val data = payload(raw,pid.command,"41%02X".format(pid.id)).drop(2)
        require(data.size == pid.bytes) { "Неверная длина PID" }
        val a = data[0]; val ab = a * 256 + data.getOrElse(1) { 0 }
        return when(pid) {
            Pid.COOLANT, Pid.INTAKE -> a - 40.0
            Pid.SHORT_TRIM, Pid.LONG_TRIM -> (a - 128) * 100.0 / 128
            Pid.RPM -> ab / 4.0
            Pid.VOLTAGE -> ab / 1000.0
            Pid.MAF -> ab / 100.0
            Pid.THROTTLE -> a * 100.0 / 255
            else -> a.toDouble()
        }
    }
    fun supported(raw: String, base: Int): Set<Int> {
        require(base in setOf(0,32,64))
        val suffix = "%02X".format(base)
        val bytes = payload(raw,"01$suffix","41$suffix").drop(2)
        require(bytes.size == 4) { "Неверная длина маски PID" }
        return (0 until 32).filter { bytes[it/8] and (128 shr (it%8)) != 0 }.map { base+it+1 }.toSet()
    }
    // ISO 14230-4 KWP, ELM headers off, single logical line only.
    fun kwpCodes(raw: String): List<String> {
        val bytes = payload(raw,"03","43").drop(1)
        require(bytes.size in setOf(2,4,6)) { "Неверная длина KWP DTC" }
        val pairs = bytes.chunked(2)
        val padding = pairs.indexOfFirst { it[0] == 0 && it[1] == 0 }
        require(padding < 0 || pairs.drop(padding).all { it[0] == 0 && it[1] == 0 }) { "Неверное заполнение KWP DTC" }
        return pairs.take(if (padding < 0) pairs.size else padding).map { (a,b) ->
            "%c%d%X%02X".format("PCBU"[a shr 6], (a shr 4) and 3, a and 15, b)
        }
    }
    // ISO 15765 CAN, ELM headers off, single logical line only.
    fun codes(raw: String): List<String> {
        val bytes = payload(raw,"03","43").drop(1)
        require(bytes.isNotEmpty()) { "Отсутствует число кодов" }
        val n = bytes[0]
        require(bytes.size == 1 + 2*n) { "Несовпадение числа кодов" }
        return bytes.drop(1).chunked(2).map { (a,b) ->
            require(a != 0 || b != 0) { "Нулевой код в списке" }
            "%c%d%X%02X".format("PCBU"[a shr 6], (a shr 4) and 3, a and 15, b)
        }
    }
}
class Session(private val exchange: Exchange) {
    private var ready = false
    private var kwp = false
    private var supported = emptySet<Int>()
    @Synchronized fun initialize(): Set<Int> {
        ready = false; kwp = false; supported = emptySet()
        val reset = exchange.request("ATZ")
        require(reset.trimEnd().endsWith('>') && reset.contains("ELM",ignoreCase=true)) { "Адаптер не распознан" }
        for (command in listOf("ATE0","ATL0","ATS1","ATH0","ATCAF1","ATSP0")) {
            val response = exchange.request(command)
            require(response.trimEnd().endsWith('>') && response.replace(">", "").lineSequence().any { it.trim().equals("OK",true) }) { "Команда $command отклонена" }
        }
        fun noConnection(raw: String): Boolean = raw.trimEnd().endsWith('>') &&
            raw.trimEnd().dropLast(1).lineSequence().map { it.trim().uppercase() }
                .filter { it.isNotEmpty() && it != "0100" && it != "SEARCHING..." }.toList() == listOf("UNABLE TO CONNECT")
        var reply = exchange.request("0100")
        if (noConnection(reply)) {
            val response = exchange.request("ATTP6")
            require(response.trimEnd().endsWith('>') && response.replace(">", "").lineSequence().any { it.trim().equals("OK",true) }) { "Адаптер отклонил пробный выбор CAN 6" }
            reply = exchange.request("0100")
            require(!noConnection(reply)) { "Нет связи с ЭБУ: автопоиск и CAN 6 не дали ответа" }
        }
        val first = Obd.supported(reply,0)
        val protoRaw = exchange.request("ATDPN").trim()
        require(protoRaw.endsWith('>')) { "Неполный ответ протокола" }
        val proto = protoRaw.dropLast(1).trim().uppercase()
        require(proto in setOf("4","5","6","7","8","9","A4","A5","A6","A7","A8","A9")) { "Поддерживаются только ISO 14230 KWP и ISO 15765 CAN" }
        kwp = proto in setOf("4","5","A4","A5")
        val all = first.toMutableSet()
        if (32 in all) all += Obd.supported(exchange.request("0120"),32)
        if (64 in all) all += Obd.supported(exchange.request("0140"),64)
        supported = all.toSet(); ready = true
        return supported
    }
    @Synchronized fun read(pid: Pid): Double {
        check(ready && pid.id in supported) { "PID не подтверждён ЭБУ" }
        return Obd.decode(pid,exchange.request(pid.command))
    }
    @Synchronized fun storedCodes(): List<String> {
        check(ready) { "Нет соединения с ЭБУ" }
        val raw = exchange.request("03")
        return if (kwp) Obd.kwpCodes(raw) else Obd.codes(raw)
    }
}
