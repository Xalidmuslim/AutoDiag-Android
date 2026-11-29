package autodiag

/** Bounded session log. Identity is adapter-reported, not proof of authenticity. */
class TraceExchange(private val delegate: Exchange, private val capacity: Int = 40) : Exchange {
    init { require(capacity in 1..200) }
    private val entries = java.util.ArrayDeque<String>()
    var identity: String? = null; private set
    var protocol: String? = null; private set
    @Synchronized fun snapshot(): List<String> = entries.toList()
    private fun append(command: String, message: String) {
        if(entries.size == capacity) entries.removeFirst()
        entries.addLast("$command → ${message.take(1000)}")
    }
    @Synchronized override fun request(command: String): String {
        if(command == "ATZ") { identity = null; protocol = null }
        if(command == "ATDPN") protocol = null
        try {
            val response = delegate.request(command)
            append(command, response.trim().replace(Regex("[\\r\\n]+"), " | "))
            if(response.trimEnd().endsWith('>')) {
                val lines = response.trimEnd().dropLast(1).lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.equals(command,true) }.toList()
                if(command == "ATZ") identity = lines.singleOrNull()?.takeIf { it.matches(Regex("ELM327(?:\\s+[A-Za-z0-9. _-]{1,60})?", RegexOption.IGNORE_CASE)) }
                if(command == "ATDPN") protocol = lines.singleOrNull()?.uppercase()?.takeIf { it.matches(Regex("A?[0-9A-C]")) }
            }
            return response
        } catch(e: Exception) {
            append(command, "Ошибка: ${e.message ?: e.javaClass.simpleName}")
            throw e
        }
    }
}
