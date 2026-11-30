package autodiag

enum class PollMode { PRIORITY, ALL, SINGLE }

fun pollingPlan(available: List<Pid>, mode: PollMode, selected: Pid?): List<Pid> {
    val all=available.distinct()
    require(all.isNotEmpty())
    if(mode==PollMode.ALL) return all
    if(mode==PollMode.SINGLE) {
        require(selected!=null && selected in all)
        return listOf(selected)
    }
    val fast=listOf(Pid.RPM,Pid.THROTTLE,Pid.RPM,Pid.MAP).filter { it in all }
    if(fast.isEmpty()) return all
    val slow=all.filter { it !in fast }
    return if(slow.isEmpty()) fast else slow.flatMap { fast+it }
}
