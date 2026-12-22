package io.arhome.finder

/** Decides which of several distance measurements taken while holding still is the surface under the crosshair. */
object HitPolicy {
    class Sample(val source: String, val meters: Double)

    /**
     * A plane is a flat guess that continues behind and between things: on a real shelf it measured the back of the
     * cupboard, 17 cm behind the jar. It is only used when nothing measured the object itself.
     */
    private val TRUST = listOf("DepthPoint", "Point", "map", "Plane")
    private const val MIN_SAMPLES = 4

    /** Median of the most trustworthy source, or null when there is too little to decide. */
    fun choose(samples: List<Sample>): Sample? {
        if (samples.size < MIN_SAMPLES * 2) return null
        val groups = samples.groupBy { it.source }
        val source = (TRUST + (groups.keys - TRUST.toSet())).firstOrNull { (groups[it]?.size ?: 0) >= MIN_SAMPLES } ?: return null
        return groups.getValue(source).sortedBy { it.meters }.let { it[it.size / 2] }
    }
}
