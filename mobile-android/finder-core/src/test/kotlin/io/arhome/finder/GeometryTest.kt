package io.arhome.finder

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeometryTest {
    private val k = Intrinsics(435.0, 435.0, 320.0, 240.0)
    private fun pose(rx: Double, ry: Double, rz: Double, x: Double, y: Double, z: Double) =
        RigidPose(RigidPose.rotation(doubleArrayOf(rx, ry, rz)), doubleArrayOf(x, y, z))

    private fun reading(truth: RigidPose, camera: RigidPose, seed: Int, noise: Double = 0.5, wrong: Int = 0): SessionReading {
        val random = Random(seed); val points = ArrayList<Double>(); val pixels = ArrayList<Double>()
        while (points.size < 300) {
            val c = doubleArrayOf(random.nextDouble(-1.0, 1.0), random.nextDouble(-.8, .8), random.nextDouble(-4.0, -1.0))
            val e = project(k, c) ?: continue
            points += truth.apply(camera.apply(c)).toList()
            val far = if (points.size / 3 <= wrong) 60.0 else 0.0
            pixels += e[0] + far + random.nextDouble(-noise, noise); pixels += e[1] + random.nextDouble(-noise, noise)
        }
        return SessionReading(camera, Reading(truth.compose(camera), 100, k, points.toDoubleArray(), pixels.toDoubleArray()), seed * 1_000_000_000L)
    }

    @Test fun inverseAndCompositionCancelOut() {
        val p = pose(.3, -.7, .2, 1.0, 2.0, 3.0)
        assertEquals(0.0, p.compose(p.inverse()).angleDegreesTo(RigidPose.IDENTITY), 1e-5)
        assertEquals(0.0, norm(p.compose(p.inverse()).t), 1e-9)
    }

    @Test fun triangulationRecoversAPointAndRejectsNoParallax() {
        fun photo(p: RigidPose, target: DoubleArray): RoomMapBuilder.Photo {
            val e = project(k, p.inverse().apply(target))!!
            return RoomMapBuilder.Photo("x", p, k, Features(1, floatArrayOf(e[0].toFloat(), e[1].toFloat()), FloatArray(64)))
        }
        val target = doubleArrayOf(.2, .1, -2.0)
        val a = photo(RigidPose.IDENTITY, target)
        val b = photo(pose(0.0, .1, 0.0, .3, 0.0, 0.0), target)
        assertTrue(distance(RoomMapBuilder.triangulate(a, 0, b, 0)!!.first, target) < 0.005)
        assertNull(RoomMapBuilder.triangulate(a, 0, photo(pose(0.0, .1, 0.0, .01, 0.0, 0.0), target), 0))
    }

    @Test fun jointRefinementCorrectsABadStartDespiteOutliers() {
        val truth = pose(.05, 1.2, -.03, 2.0, .1, -1.0)
        val readings = (1..4).map { reading(truth, pose(0.0, it * .15, 0.0, it * .1, 0.0, 0.0), it, wrong = 15) }
        val start = pose(.02, .03, 0.0, .08, -.05, .06).compose(truth)
        val found = JointAlignment.refine(start, readings)
        assertTrue(distance(found.apply(doubleArrayOf(0.0, 0.0, -2.0)), truth.apply(doubleArrayOf(0.0, 0.0, -2.0))) < 0.01)
        assertTrue(found.angleDegreesTo(truth) < 0.3)
    }

    @Test fun trackerNeedsThreeAgreeingViewpoints() {
        val truth = pose(0.0, .4, 0.0, 1.0, 0.0, 0.0)
        val wrong = pose(0.0, 2.0, 0.0, -2.0, 0.0, 1.0)
        val tracker = AlignmentTracker()
        fun camera(n: Int) = pose(0.0, n * .2, 0.0, n * .1, 0.0, 0.0)
        assertNull(tracker.add(reading(truth, camera(1), 1)))
        assertNull("the same viewpoint must not count twice", tracker.add(reading(truth, camera(1), 2)))
        assertNull(tracker.add(reading(wrong, camera(2), 3)))
        assertNull(tracker.add(reading(truth, camera(3), 4)))
        val found = tracker.add(reading(truth, camera(4), 5))
        assertNotNull(found)
        assertEquals(3, found!!.supporting)
        assertTrue(distance(found.mapFromSession.t, truth.t) < 0.02)
    }

    @Test fun pointerLeadsToTheTargetInEveryDirection() {
        // Identity view; 90 degree square projection in OpenGL column-major order.
        val view = FloatArray(16) { if (it % 5 == 0) 1f else 0f }
        val projection = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, -1f, -1f, 0f, 0f, -.1f, 0f)
        fun at(x: Double, y: Double, z: Double) = Pointer.of(view, projection, doubleArrayOf(x, y, z), 1000, 1000)
        at(.5, .5, -1.0).let { assertTrue(it.onScreen); assertEquals(750f, it.x, 1f); assertEquals(250f, it.y, 1f) }
        assertTrue(at(0.0, 0.0, -1.0).arrived)
        assertTrue(!at(0.0, 0.0, -3.0).arrived)
        at(3.0, 0.0, -1.0).let { assertTrue(!it.onScreen); assertEquals(0f, it.angle, .01f) }
        assertEquals(Math.PI / 2, at(0.0, -3.0, -1.0).angle.toDouble(), .01)
        at(-1.0, 0.0, 2.0).let { assertTrue("behind is never on screen", !it.onScreen); assertEquals(Math.PI, Math.abs(it.angle.toDouble()), .01) }
    }

    private fun looking(yaw: Double, pitch: Double, x: Double = 0.0): RigidPose {
        val turn = RigidPose(RigidPose.rotation(doubleArrayOf(0.0, Math.toRadians(-yaw), 0.0)), doubleArrayOf(x, 0.0, 0.0))
        return turn.compose(pose(Math.toRadians(pitch), 0.0, 0.0, 0.0, 0.0, 0.0))
    }

    @Test fun coverageAsksForBothLapsInOrder() {
        val (yaw, pitch) = Coverage.direction(looking(90.0, 40.0))
        assertEquals(Math.PI / 2, yaw, 1e-6); assertEquals(40.0, pitch, 1e-6)
        val c = Coverage(); var n = 0
        fun shot(yaw: Double, pitch: Double, x: Double = 0.0) = "${n++}".also { c.add(it, looking(yaw, pitch, x)) }
        val front = (0 until 360 step 10).map { shot(it.toDouble(), 0.0) }
        assertEquals("turning on the spot is not enough", Coverage.Lap.FRONT, c.state().next)
        for (a in 0 until 360 step 10) shot(a.toDouble(), 0.0, .25)
        assertEquals(Coverage.Lap.DOWN, c.state().next)
        val floor = (0 until 360 step 15).map { shot(it.toDouble(), -40.0, .25); shot(it.toDouble(), -40.0) }
        assertEquals("the floor must be tied to what is above", Coverage.Lap.DOWN, c.state().next)
        assertEquals(Coverage.Box.LOOSE, c.state().boxes.getValue(Coverage.Lap.DOWN)[3])
        c.tie(front[9], front[10])
        assertTrue("side by side does not tie rows", c.state().tied.none { it })
        c.tie(front[9], floor[6])
        assertEquals(Coverage.Box.DONE, c.state().boxes.getValue(Coverage.Lap.DOWN)[3])
        assertEquals("the box beside it is held too", Coverage.Box.DONE, c.state().boxes.getValue(Coverage.Lap.DOWN)[4])
        assertEquals(Coverage.Box.LOOSE, c.state().boxes.getValue(Coverage.Lap.DOWN)[8])
        assertEquals(5, c.state().target(Math.toRadians(100.0))!!.column)
        for (a in 0 until 24) c.tie(front[a * 3 / 2], floor[a])
        assertNull("the ceiling is never requested", c.state().next)
    }

    @Test fun theGyroscopeRevealsAJumpButNotDrift() {
        val guard = HeadingGuard(); var t = 0L
        fun feed(ar: Double, gyro: Double): Double? { t += 33_000_000L; return guard.add(t, ar, gyro) }
        for (n in 0 until 3000) assertNull("normal turning and slow drift", feed(LiveLinker.wrap(n * .01), LiveLinker.wrap(n * .01 + 1 + n * 1e-4)))
        assertNull("one odd frame is only a clock difference", feed(LiveLinker.wrap(30.0 + 1), LiveLinker.wrap(30.0 + 1.3)))
        for (n in 0 until 3) assertNull(feed(LiveLinker.wrap(30.0), LiveLinker.wrap(31.3)))
        val turn = (0 until 10).firstNotNullOf { feed(LiveLinker.wrap(30.0 + 2.0), LiveLinker.wrap(31.3)) }
        assertEquals("brings headings back to those before", -2.0, turn, .05)
        assertNull("only once", feed(LiveLinker.wrap(32.0), LiveLinker.wrap(31.3)))
    }

    @Test fun adjustingAllPhotosRemovesDriftAndLeavesGoodPosesAlone() {
        val random = Random(7)
        // Two rows of a lap around the room, as the app asks for.
        val truth = List(48) { n -> val a = n % 24 * 15.0
            looking(a, if (n < 24) 0.0 else -35.0).let { RigidPose(it.r, doubleArrayOf(.35 * Math.cos(Math.toRadians(a)), if (n < 24) 0.0 else -.05, .35 * Math.sin(Math.toRadians(a)))) } }
        val world = List(1500) { val a = random.nextDouble(0.0, 2 * Math.PI); doubleArrayOf(2.2 * Math.cos(a), random.nextDouble(-1.6, 1.0), 2.2 * Math.sin(a)) }
        fun seen(p: RigidPose) = world.map { w -> project(k, p.inverse().apply(w))?.takeIf { it[0] in 0.0..640.0 && it[1] in 0.0..480.0 } }
        val views = truth.map(::seen)
        val links = truth.indices.flatMap { i -> (i + 1 until truth.size).mapNotNull { j ->
            val both = world.indices.filter { views[i][it] != null && views[j][it] != null }.take(40)
            if (both.size < 25 || distance(truth[i].t, truth[j].t) < .08) null else GlobalAdjustment.Link(i, j, both.flatMap { w ->
                val a = ray(k, views[i][w]!![0] + random.nextDouble(-.7, .7), views[i][w]!![1] + random.nextDouble(-.7, .7))
                val b = ray(k, views[j][w]!![0] + random.nextDouble(-.7, .7), views[j][w]!![1] + random.nextDouble(-.7, .7))
                listOf(a[0], a[1], b[0], b[1]) }.toDoubleArray())
        } }
        val step = BooleanArray(48) { it > 0 }
        // Each step adds a small error, always to the same side.
        val drifted = ArrayList(truth.take(1))
        for (n in 1 until 48) drifted += drifted[n - 1].compose(truth[n - 1].inverse().compose(truth[n])).compose(pose(0.0, .004, 0.0, .004, 0.0, 0.0))
        // Compared by the position of the last photo seen from the first: the map as a whole may turn.
        fun worst(p: List<RigidPose>) = truth.indices.maxOf { distance(p[0].inverse().compose(p[it]).t, truth[0].inverse().compose(truth[it]).t) }
        val fixed = GlobalAdjustment.solve(drifted, links, 435.0, step)
        assertTrue(fixed.applied)
        assertTrue("from ${worst(drifted)} to ${worst(fixed.poses)}", worst(fixed.poses) * 3 < worst(drifted))
        val same = GlobalAdjustment.solve(truth, links, 435.0, step)
        assertTrue(worst(same.poses) < .01)
    }

    @Test fun savedPlacesFollowTheirPhotosWhenTheMapImproves() {
        fun frame(id: String, p: RigidPose) = MapFrame(id, p, k, Features(0, FloatArray(0), FloatArray(0)), FloatArray(0))
        val shift = pose(0.0, .02, 0.0, .08, 0.0, -.03)
        val old = RoomMap(listOf(frame("a", looking(0.0, 0.0)), frame("b", looking(20.0, 0.0, .2)), frame("behind", looking(180.0, 0.0))))
        val new = RoomMap(old.frames.map { frame(it.id, if (it.id == "behind") it.mapFromCamera else shift.compose(it.mapFromCamera)) })
        val place = doubleArrayOf(.1, 0.0, -1.5)
        assertEquals(0.0, distance(new.carry(old, place), shift.apply(place)), 1e-9)
        assertEquals("out of every photo: stays", 0.0, distance(new.carry(old, doubleArrayOf(0.0, 9.0, 0.0)), doubleArrayOf(0.0, 9.0, 0.0)), 1e-9)
    }

    @Test fun theEndOfTheWalkIsComparedWithItsBeginning() {
        val poses = (0..40).map { looking(it * 9.0, 0.0, if (it % 2 == 0) 0.0 else .2) }
        assertTrue(39 in RoomMapBuilder.partners(poses, 0))
        assertTrue(20 !in RoomMapBuilder.partners(poses, 0))
    }

    @Test fun aPoseJumpIsNoticedInTheImages() {
        val random = Random(4)
        val points = List(80) { doubleArrayOf(random.nextDouble(-1.0, 1.0), random.nextDouble(-.8, .8), random.nextDouble(-3.0, -1.2)) }
        fun photo(real: RigidPose, claimed: RigidPose): RoomMapBuilder.Photo {
            val pixels = points.map { project(k, real.inverse().apply(it))!! }
            return RoomMapBuilder.Photo("p", claimed, k, Features(80, FloatArray(160) { pixels[it / 2][it % 2].toFloat() }, FloatArray(80 * 64)))
        }
        val pairs = IntArray(160) { it / 2 }
        val second = pose(0.0, .15, 0.0, .15, 0.0, 0.0)
        val a = photo(RigidPose.IDENTITY, RigidPose.IDENTITY)
        assertTrue(RoomMapBuilder.consistent(a, photo(second, second), pairs))
        assertTrue(!RoomMapBuilder.consistent(a, photo(second, pose(0.0, 2.1, 0.0, .4, 0.0, .2)), pairs))
        assertTrue("no matches is no proof", !RoomMapBuilder.consistent(a, photo(second, second), IntArray(0)))
    }

    @Test fun measuringPrefersTheObjectToThePlaneBehindIt() {
        // Distances from a real shelf: the jar was at 0.68 m and the plane behind it at 0.84 m.
        val real = List(9) { HitPolicy.Sample("DepthPoint", .66 + it * .003) } + List(15) { HitPolicy.Sample("Plane", .84) }
        assertEquals(.672, HitPolicy.choose(real)!!.meters, .001)
        assertEquals("Plane", HitPolicy.choose(List(20) { HitPolicy.Sample("Plane", 1.0) })!!.source)
        assertNull(HitPolicy.choose(List(3) { HitPolicy.Sample("DepthPoint", 1.0) }))
    }
}
