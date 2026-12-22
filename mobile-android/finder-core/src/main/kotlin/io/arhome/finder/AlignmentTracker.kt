package io.arhome.finder

/** Trusted alignment. [supporting] of [considered] independent viewpoints agree with it. */
class Alignment(val mapFromSession: RigidPose, val supporting: Int, val considered: Int) {
    val sessionFromMap: RigidPose = mapFromSession.inverse()
}

/**
 * Never trusts one image. Readings only count once per viewpoint, because repeating the same view
 * repeats the same mistake. Until enough viewpoints agree there is no position at all.
 */
class AlignmentTracker {
    private val history = ArrayDeque<SessionReading>()
    @Volatile var current: Alignment? = null
        private set
    val viewpoints: Int @Synchronized get() = history.size

    @Synchronized
    fun add(item: SessionReading): Alignment? {
        history.removeAll { item.timestampNs - it.timestampNs > MAX_AGE_NS }
        val same = history.indexOfFirst {
            distance(it.sessionFromCamera.t, item.sessionFromCamera.t) < MIN_MOVE_METERS &&
                it.sessionFromCamera.angleDegreesTo(item.sessionFromCamera) < MIN_TURN_DEGREES
        }
        if (same >= 0) {
            val old = history[same]
            if (old.reading.inliers >= item.reading.inliers && item.timestampNs - old.timestampNs < REFRESH_NS) return current
            history.removeAt(same)
        }
        history.addLast(item)
        while (history.size > MAX_HISTORY) history.removeFirst()

        val at = item.sessionFromCamera.t
        val group = agree(history, at)
        val previous = current
        current = if (group.size < MIN_SUPPORT) {
            // Old readings expire; the position survives only while new ones keep confirming it.
            previous?.takeIf { JointAlignment.consistent(it.mapFromSession, item, SUPPORT_ERROR_PX) >= RoomLocator.MIN_INLIERS }
        } else {
            // All readings take part: the robust refinement ignores the matches that do not fit.
            val refined = JointAlignment.refine(group.maxByOrNull { it.reading.inliers }!!.mapFromSession, history)
            val supporting = history.count {
                JointAlignment.consistent(refined, it, SUPPORT_ERROR_PX) >= maxOf(RoomLocator.MIN_INLIERS, it.reading.inliers / 3)
            }
            if (supporting < MIN_SUPPORT) null else Alignment(refined, supporting, history.size)
        }
        return current
    }

    @Synchronized
    fun reset() { history.clear(); current = null }

    companion object {
        /** Largest set of readings that put the place [at] (session coordinates) in the same spot. */
        internal fun agree(readings: List<SessionReading>, at: DoubleArray): List<SessionReading> = readings.map { a ->
            readings.filter { b ->
                distance(a.mapFromSession.apply(at), b.mapFromSession.apply(at)) < MAX_DISAGREEMENT_METERS &&
                    a.mapFromSession.angleDegreesTo(b.mapFromSession) < MAX_DISAGREEMENT_DEGREES
            }
        }.maxByOrNull { g -> g.sumOf { it.reading.inliers } }!!

        const val MIN_SUPPORT = 3
        const val MAX_HISTORY = 14
        const val MAX_AGE_NS = 90_000_000_000L
        const val REFRESH_NS = 20_000_000_000L
        const val MIN_MOVE_METERS = 0.06
        const val MIN_TURN_DEGREES = 6.0
        const val MAX_DISAGREEMENT_METERS = 0.25
        const val MAX_DISAGREEMENT_DEGREES = 7.0
        const val SUPPORT_ERROR_PX = 15.0
    }
}
