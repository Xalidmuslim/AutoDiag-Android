package autodiag

fun main() {
    var n = 0
    fun test(name: String, block: () -> Unit) { block(); n++; println("PASS $name") }
    fun rejects(block: () -> Unit) { check(runCatching(block).isFailure) }
    test("RPM with echo and search") { check(Obd.decode(Pid.RPM, "010C\rSEARCHING...\r41 0C 1A F8\r>") == 1726.0) }
    test("coolant") { check(Obd.decode(Pid.COOLANT, "41057B>") == 83.0) }
    test("speed") { check(Obd.decode(Pid.SPEED, "41 0D 00>") == 0.0) }
    test("fuel trim signed") { check(Obd.decode(Pid.SHORT_TRIM, "41 06 40>") == -50.0) }
    test("battery module voltage") { check(Obd.decode(Pid.VOLTAGE, "41 42 36 B0>") == 14.0) }
    test("no data never zero") { rejects { Obd.decode(Pid.RPM, "NO DATA>") } }
    test("wrong PID and truncated response") { rejects { Obd.decode(Pid.RPM, "41 05 80>") }; rejects { Obd.decode(Pid.RPM, "41 0C 10>") } }
    test("ambiguous responders") { rejects { Obd.decode(Pid.RPM, "41 0C 10 00\r41 0C 20 00>") } }
    test("CAN stored codes") { check(Obd.codes("43 02 01 33 C1 00>") == listOf("P0133", "U0100")) }
    test("CAN no stored codes") { check(Obd.codes("43 00>").isEmpty()) }
    test("CAN truncated and multiline rejected") { rejects { Obd.codes("43 02 01 33>") }; rejects { Obd.codes("00A\r0: 43 04 01 33 02\r1: 00 C1 00 04 20>") } }
    test("supported PID bitmap") { check(Obd.supported("41 00 08 18 00 00>",0) == setOf(5,12,13)) }
    test("fake session reads only") {
        val commands = mutableListOf<String>()
        val session = Session(Exchange { cmd -> commands += cmd; when(cmd) { "ATZ" -> "ELM327 v1.5>"; "0100" -> "41 00 08 18 00 00>"; "ATDPN" -> "A6>"; "0105" -> "41 05 7B>"; "03" -> "43 01 01 33>"; else -> "OK>" } })
        check(session.initialize() == setOf(5,12,13)); check(session.read(Pid.COOLANT) == 83.0); check(session.storedCodes() == listOf("P0133")); check(commands.none { it == "04" })
    }
    test("non CAN rejected") { val s=Session(Exchange { when(it) { "ATZ" -> "ELM327>"; "0100" -> "41 00 08 18 00 00>"; "ATDPN" -> "A3>"; else -> "OK>" } }); rejects { s.initialize() } }
    test("trace captures adapter identity and protocol") {
        val trace = TraceExchange(Exchange { if(it == "ATZ") "ELM327 v1.5>" else "A6>" })
        trace.request("ATZ"); trace.request("ATDPN")
        check(trace.snapshot().size == 2)
        check(trace.identity == "ELM327 v1.5"); check(trace.protocol == "A6")
    }
    test("trace captures transport failures without hiding them") {
        val trace = TraceExchange(Exchange { throw java.io.IOException("timeout") })
        rejects { trace.request("0100") }
        check(trace.snapshot().single().contains("timeout")); check(trace.identity == null)
    }
    test("trace bounded history and response length") {
        val trace = TraceExchange(Exchange { "X".repeat(2000) + ">" }, 2)
        repeat(3) { trace.request("010$it") }
        check(trace.snapshot().size == 2)
        check(trace.snapshot().first().startsWith("0101")); check(trace.snapshot().last().length < 1100)
    }
    test("identity rejects incomplete and misleading replies") {
        val trace = TraceExchange(Exchange { "ELM327 v1.5" }); trace.request("ATZ"); check(trace.identity == null)
        val bad = TraceExchange(Exchange { "NO ELM327 v1.5>" }); bad.request("ATZ"); check(bad.identity == null)
    }
    println("$n tests passed")
}
