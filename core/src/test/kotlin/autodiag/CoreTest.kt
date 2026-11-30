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
    test("Polo log: automatic search fails, fixed CAN succeeds") {
        val commands = mutableListOf<String>()
        var attempts = 0
        val session = Session(Exchange { cmd -> commands += cmd; when(cmd) {
            "ATZ" -> "ELM327 v1.5>"
            "0100" -> if (++attempts == 1) "SEARCHING...\rUNABLE TO CONNECT\r>" else "41 00 08 18 00 00>"
            "ATDPN" -> "6>"
            else -> "OK>"
        } })
        check(session.initialize() == setOf(5,12,13))
        check(commands.takeLast(4) == listOf("0100","ATTP6","0100","ATDPN"))
    }
    test("CAN fallback fails once and does not enable reading") {
        var attempts = 0
        val session = Session(Exchange { cmd -> when(cmd) {
            "ATZ" -> "ELM327 v1.5>"
            "0100" -> { attempts++; "UNABLE TO CONNECT>" }
            else -> "OK>"
        } })
        rejects { session.initialize() }; check(attempts == 2)
        rejects { session.read(Pid.COOLANT) }
    }
    test("invalid or ambiguous reply does not trigger protocol fallback") {
        val commands = mutableListOf<String>()
        val session = Session(Exchange { cmd -> commands += cmd; when(cmd) {
            "ATZ" -> "ELM327 v1.5>"
            "0100" -> "41 00 08 18 00 00\r41 00 00 00 00 00>"
            else -> "OK>"
        } })
        rejects { session.initialize() }; check("ATTP6" !in commands)
    }
    test("automatic CAN success does not trigger fallback") {
        val commands = mutableListOf<String>()
        val session = Session(Exchange { cmd -> commands += cmd; when(cmd) {
            "ATZ" -> "ELM327 v1.5>"
            "0100" -> "41 00 08 18 00 00>"
            "ATDPN" -> "A6>"
            else -> "OK>"
        } })
        check(session.initialize() == setOf(5,12,13)); check("ATTP6" !in commands)
    }
    test("Polo A4 observed response initializes KWP and reads RPM and codes") {
        val commands = mutableListOf<String>()
        val session = Session(Exchange { cmd -> commands += cmd; when(cmd) {
            "ATZ" -> "ATZ\rELM327 v1.5>"
            "0100" -> "SEARCHING...\r41 00 BE 3E B8 11\r>"
            "ATDPN" -> "A4>"
            "0120" -> "41 20 00 00 00 01>"
            "0140" -> "41 40 40 00 00 00>"
            "010C" -> "41 0C 0D 48>"
            "03" -> "43 01 33 02 44 00 00>"
            else -> "OK>"
        } })
        check(session.initialize().containsAll(setOf(5,12,13,66)))
        check(session.read(Pid.RPM) == 850.0)
        check(session.storedCodes() == listOf("P0133", "P0244"))
        check("ATTP6" !in commands && "04" !in commands)
    }
    test("KWP fast init reads no stored codes from explicit zero pairs") {
        val session = Session(Exchange { cmd -> when(cmd) {
            "ATZ" -> "ELM327 v1.5>"
            "0100" -> "41 00 08 18 00 00>"
            "ATDPN" -> "5>"
            "03" -> "43 00 00 00 00 00 00>"
            else -> "OK>"
        } })
        session.initialize(); check(session.storedCodes().isEmpty())
    }
    test("KWP rejects CAN layout, NO DATA and truncated codes") {
        for (reply in listOf("43 01 01 33>", "NO DATA>", "43 01>", "43>", "43 00 00 01 33>")) {
            val session = Session(Exchange { cmd -> when(cmd) {
                "ATZ" -> "ELM327 v1.5>"
                "0100" -> "41 00 08 18 00 00>"
                "ATDPN" -> "4>"
                "03" -> reply
                else -> "OK>"
            } })
            session.initialize(); rejects { session.storedCodes() }
        }
    }
    test("incomplete protocol identification cannot enable diagnostics") {
        val session = Session(Exchange { cmd -> when(cmd) {
            "ATZ" -> "ELM327 v1.5>"
            "0100" -> "41 00 08 18 00 00>"
            "ATDPN" -> "A4"
            else -> "OK>"
        } })
        rejects { session.initialize() }; rejects { session.storedCodes() }
    }
    test("history is bounded and retains actual sample timestamps") {
        val h = SampleHistory(3)
        check(h.snapshot().isEmpty())
        h.append(100,4.0); h.append(200,8.0); h.append(400,6.0); h.append(900,3.0)
        check(h.snapshot() == listOf(Sample(200,8.0), Sample(400,6.0), Sample(900,3.0)))
    }
    test("history rejects invalid and out-of-order values without mutation") {
        val h = SampleHistory(3)
        h.append(900,3.0)
        val before = h.snapshot()
        rejects { h.append(500,1.0) }; rejects { h.append(1000,Double.NaN) }
        check(h.snapshot() == before)
    }
    test("history reset does not mutate prior snapshots") {
        val h = SampleHistory(3)
        h.append(100,4.0)
        val before = h.snapshot()
        h.clear(); check(h.snapshot().isEmpty()); check(before == listOf(Sample(100,4.0)))
    }
    test("live publication per response, timestamps and wrap-around") {
        val events = mutableListOf<String>()
        val reader=LiveReader(listOf("RPM","COOLANT"))
        var now=100L
        fun step()=reader.step({ key -> events += "read:$key"; now+=50; 42.0 }, { now }) { key, sample ->
            check(sample == Sample(now,42.0)); events += "publish:$key"
        }
        step(); check(events == listOf("read:RPM","publish:RPM"))
        step(); step()
        check(events == listOf("read:RPM","publish:RPM","read:COOLANT","publish:COOLANT","read:RPM","publish:RPM"))
    }
    test("failed live request never publishes and cursor stays put") {
        val reader=LiveReader(listOf("RPM","COOLANT"))
        reader.step({1.0},{100L}) { _,_-> }
        var published=false
        rejects { reader.step({ throw IllegalStateException("timeout") }, {200L}) { _,_->published=true } }
        check(!published)
        reader.step({2.0},{300L}) { key,sample -> check(key=="COOLANT" && sample==Sample(300L,2.0)) }
    }
    test("live single PID and empty configuration") {
        val reader=LiveReader(listOf("RPM","RPM"))
        val keys=mutableListOf<String>()
        repeat(3){reader.step({1.0},{100L}){key,_->keys+=key}}
        check(keys==listOf("RPM","RPM","RPM"))
        rejects { LiveReader(emptyList<String>()) }
    }
    test("live rate based on real timestamps, not configured delay") {
        check(sampleRateHz(listOf(Sample(100,0.0),Sample(600,1.0)))==2.0)
        check(sampleRateHz(listOf(Sample(100,0.0)))==null)
        check(sampleRateHz(listOf(Sample(100,0.0),Sample(100,0.0)))==null)
    }
    test("priority plan interleaves fast sensors and covers all supported PIDs") {
        val all=listOf(Pid.COOLANT,Pid.RPM,Pid.THROTTLE,Pid.MAP,Pid.INTAKE,Pid.SHORT_TRIM,Pid.LONG_TRIM,Pid.SPEED)
        val plan=pollingPlan(all,PollMode.PRIORITY,null)
        check(plan.toSet()==all.toSet()); check(plan.count{it==Pid.RPM}==10); check(plan.count{it==Pid.COOLANT}==1)
        val emitted=mutableListOf<Pid>()
        val reader=LiveReader(plan,allowRepeats=true)
        repeat(plan.size){reader.step({1.0},{100L}) { pid,_->emitted+=pid }}
        check(emitted==plan)
    }
    test("all and single modes select only supported sensors") {
        val all=listOf(Pid.COOLANT,Pid.RPM)
        check(pollingPlan(all,PollMode.ALL,null)==all)
        check(pollingPlan(all,PollMode.SINGLE,Pid.RPM)==listOf(Pid.RPM))
        rejects { pollingPlan(all,PollMode.SINGLE,Pid.MAF) }
        rejects { pollingPlan(emptyList(),PollMode.ALL,null) }
    }
    test("priority falls back gracefully with only slow or partial fast sensors") {
        check(pollingPlan(listOf(Pid.COOLANT),PollMode.PRIORITY,null)==listOf(Pid.COOLANT))
        check(pollingPlan(listOf(Pid.RPM,Pid.COOLANT),PollMode.PRIORITY,null)==listOf(Pid.RPM,Pid.RPM,Pid.COOLANT))
    }
    println("$n tests passed")
}
