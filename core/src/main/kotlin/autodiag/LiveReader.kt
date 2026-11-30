package autodiag

/** One sequential request per step, with publication before another request. */
class LiveReader<T>(keys: List<T>, allowRepeats: Boolean = false) {
    private val keys=if(allowRepeats) keys.toList() else keys.distinct()
    private var cursor=0
    init { require(this.keys.isNotEmpty()) }
    fun step(read: (T)->Double, now: ()->Long, publish: (T,Sample)->Unit) {
        val key=keys[cursor]
        val value=read(key)
        val sample=Sample(now(),value)
        require(sample.millis>=0 && value.isFinite())
        publish(key,sample)
        cursor=(cursor+1)%keys.size
    }
}

/** Frequency between the two latest real responses, not a configured target. */
fun sampleRateHz(samples: List<Sample>): Double? {
    if(samples.size<2) return null
    val delta=samples.last().millis-samples[samples.lastIndex-1].millis
    return if(delta>0) 1000.0/delta else null
}
