package io.arhome.finder

import java.io.File
import javax.imageio.ImageIO
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Runs the shipped code on a real captured room (an extracted map ZIP in ARHOME_PRIVATE_MAP).
 * Home photos are private and this repository is public, so the capture is never committed and CI skips this test.
 */
class PrivateRoomTest {
    @Test fun findsAPlaceFromPhotosTheMapHasNeverSeen() {
        val path = System.getenv("ARHOME_PRIVATE_MAP").orEmpty()
        assumeTrue("No private capture configured", path.isNotEmpty())
        nu.pattern.OpenCV.loadLocally()
        val assets = File("../app/src/main/assets")
        XFeatEngine(File(assets, "xfeat.onnx").readBytes(), File(assets, "matcher.onnx").readBytes()).use { engine ->
            val json = JSONObject(File(path, "manifest.json").readText()).getJSONArray("keyframes")
            var started = System.nanoTime()
            val photos = (0 until json.length()).map { n ->
                val f = json.getJSONObject(n); val i = f.getJSONObject("intrinsics")
                fun floats(o: JSONObject, name: String) = o.getJSONArray(name).let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }
                val image = ImageIO.read(File(path, f.getString("image")))
                val gray = ByteArray(image.width * image.height) { p ->
                    val c = image.getRGB(p % image.width, p / image.width)
                    ((c shr 16 and 255) * .299 + (c shr 8 and 255) * .587 + (c and 255) * .114 + .5).toInt().toByte()
                }
                val focal = floats(i, "focalLengthPixels"); val center = floats(i, "principalPointPixels")
                RoomMapBuilder.Photo(f.getString("id"), RigidPose.of(floats(f, "poseTranslationMeters"), floats(f, "poseRotationQuaternion")),
                    Intrinsics(focal[0].toDouble(), focal[1].toDouble(), center[0].toDouble(), center[1].toDouble()),
                    engine.extract(gray, image.width, image.height))
            }
            val mirrored = (25 until json.length()).map { n ->
                val image = ImageIO.read(File(path, json.getJSONObject(n).getString("image")))
                val w = image.width
                val gray = ByteArray(w * image.height) { p -> (image.getRGB(w - 1 - p % w, p / w) shr 8 and 255).toByte() }
                RoomMapBuilder.Photo("m$n", photos[n].mapFromCamera, photos[n].k, engine.extract(gray, w, image.height))
            }
            println("features: ${(System.nanoTime() - started) / 1_000_000 / photos.size} ms/photo")

            // Checked one by one, as the app does while mapping. A steady capture must not interrupt the user.
            started = System.nanoTime()
            val live = LiveLinker(engine)
            val links = photos.map { live.add(it) }
            println("live ${(System.nanoTime() - started) / 1_000_000 / photos.size} ms/photo: " + links.withIndex().filter { it.value != LiveLinker.Link.SAME }.joinToString { "${it.index} ${it.value}" })
            val middle = photos[photos.size / 2]
            val again = LiveLinker(engine).also { l -> photos.take(photos.size / 2 + 1).forEach { l.add(it) } }.find(middle)
            println("back at photo ${middle.id}: ${again?.known?.photo?.id} inliers ${again?.inliers} fit ${again?.let(LiveLinker::fit)} yaw ${again?.yawOffset}")

            // Every fourth photo is hidden from the map and located on its own.
            started = System.nanoTime()
            val hidden = photos.filterIndexed { n, _ -> n % 4 == 1 }
            val known = RoomMapBuilder(engine).build(photos.filterIndexed { n, _ -> n % 4 != 1 })
            println("reserved map ${(System.nanoTime() - started) / 1_000_000} ms, weak ${known.weakFrames}")
            val alone = RoomLocator(engine, known)
            val errors = hidden.map { p -> alone.locate(p.features, p.k)?.let { distance(it.mapFromCamera.t, p.mapFromCamera.t) } }
            println("reserved photos: " + errors.joinToString { e -> e?.let { "%.2f".format(it) } ?: "none" })
            assertTrue(errors.count { it != null && it < 0.30 } * 10 >= errors.size * 7)
            if (System.getenv("ARHOME_SECOND_PASS") == "no") return

            // Second pass over the room is only seen by the locator.
            val split = 25
            started = System.nanoTime()
            val built = RoomMapBuilder(engine).build(photos.take(split))
            val file = File.createTempFile("room", ".bin"); built.save(file)
            val map = RoomMap.load(file); file.delete()
            assertEquals(built.frames.sumOf { it.pointCount }, map.frames.sumOf { it.pointCount })
            println("map: ${(System.nanoTime() - started) / 1_000_000} ms, ${map.frames.sumOf { it.pointCount }} points, " +
                "${map.connectedFrames}/${map.frames.size} connected photos")

            val locator = RoomLocator(engine, map); val tracker = AlignmentTracker()
            val fused = ArrayList<Double>()
            for (p in photos.drop(split)) {
                started = System.nanoTime()
                val reading = locator.locate(p.features, p.k)
                val alignment = reading?.let { tracker.add(SessionReading(p.mapFromCamera, it, 1L)) } ?: tracker.current
                val ms = (System.nanoTime() - started) / 1_000_000
                // Same ARCore session, so the true map-from-session transform is the identity.
                val single = reading?.let { distance(it.mapFromCamera.t, p.mapFromCamera.t) }
                val target = p.mapFromCamera.apply(doubleArrayOf(0.0, 0.0, -1.5))
                val joint = alignment?.let { distance(it.mapFromSession.apply(target), target) }
                joint?.let(fused::add)
                println("photo ${p.id}: one ${single?.let { "%.2f".format(it) }} m (${reading?.inliers}) -> joint " +
                    "${joint?.let { "%.2f".format(it) }} m (${alignment?.supporting}/${alignment?.considered}) $ms ms" +
                    (alignment?.let { " X0=" + it.mapFromSession.t.joinToString { v -> "%.2f".format(v) } } ?: ""))
            }
            // A mirrored room does not exist: the app must stay silent instead of inventing a position.
            val impossible = AlignmentTracker()
            for (p in mirrored) locator.locate(p.features, p.k)?.let { impossible.add(SessionReading(p.mapFromCamera, it, 1L)) }
            println("mirrored room: ${impossible.viewpoints} single readings, alignment ${impossible.current}")
            assertEquals(null, impossible.current)
            assertTrue("no alignment", fused.isNotEmpty())
            assertTrue("place error ${fused.last()} m", fused.last() < 0.20)
        }
    }
}
