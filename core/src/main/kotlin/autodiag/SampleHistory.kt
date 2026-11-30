package autodiag

data class Sample(val millis: Long, val value: Double)
class SampleHistory(private val capacity: Int = 60) {
    init { require(capacity in 2..600) }
    private val samples = java.util.ArrayDeque<Sample>()
    fun append(millis: Long, value: Double) {
        require(millis >= 0 && value.isFinite())
        require(samples.isEmpty() || millis >= samples.last.millis)
        if (samples.size == capacity) samples.removeFirst()
        samples.addLast(Sample(millis, value))
    }
    fun snapshot(): List<Sample> = samples.toList()
    fun clear() = samples.clear()
}
