package io.arhome.finder

import java.io.File
import javax.imageio.ImageIO
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Repeats a real phone session with today's code: rebuilds the map, saves the item again and looks for it again.
 * ARHOME_DIAGNOSTIC points to an extracted "map and diagnostics" ZIP. Never committed: it holds photos of a home.
 */
class DiagnosticReplayTest {
    private fun doubles(a: JSONArray) = DoubleArray(a.length()) { a.getDouble(it) }
    private fun pose(o: JSONObject) = RigidPose(doubles(o.getJSONArray("r")), doubles(o.getJSONArray("t")))
    private fun gray(file: File): ByteArray {
        val image = ImageIO.read(file)
        return if (image.raster.numBands == 1) ByteArray(image.width * image.height) { image.raster.getSample(it % image.width, it / image.width, 0).toByte() }
        else ByteArray(image.width * image.height) { p ->
            val c = image.getRGB(p % image.width, p / image.width)
            ((c shr 16 and 255) * .299 + (c shr 8 and 255) * .587 + (c and 255) * .114 + .5).toInt().toByte()
        }
    }

    @Test fun replay() {
        val path = System.getenv("ARHOME_DIAGNOSTIC").orEmpty()
        assumeTrue(path.isNotEmpty())
        nu.pattern.OpenCV.loadLocally()
        val assets = File("../app/src/main/assets")
        XFeatEngine(File(assets, "xfeat.onnx").readBytes(), File(assets, "matcher.onnx").readBytes()).use { engine ->
            val json = JSONObject(File(path, "manifest.json").readText()).getJSONArray("keyframes")
            val photos = (0 until json.length()).map { n ->
                val f = json.getJSONObject(n); val i = f.getJSONObject("intrinsics")
                fun floats(name: String) = f.getJSONArray(name).let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }
                val c = doubles(i.getJSONArray("focalLengthPixels")) + doubles(i.getJSONArray("principalPointPixels"))
                RoomMapBuilder.Photo(f.getString("id"), RigidPose.of(floats("poseTranslationMeters"), floats("poseRotationQuaternion")),
                    Intrinsics(c[0], c[1], c[2], c[3]), engine.extract(gray(File(path, f.getString("image"))), 640, 480))
            }
            val live = LiveLinker(engine)
            var spent = 0L
            for (p in photos) {
                val t = System.nanoTime(); val link = live.add(p); spent += System.nanoTime() - t
                if (link != LiveLinker.Link.SAME || !live.joined) println("live ${p.id} $link piece ${live.piece} ties ${live.bridges} yaw %.0f".format(Math.toDegrees(live.yawOffset)))
            }
            println("live ${spent / 1_000_000 / photos.size} ms per photo")
            if (System.getenv("ARHOME_LIVE_ONLY") == "yes") return
            val builder = RoomMapBuilder(engine)
            val started = System.nanoTime()
            val map = builder.build(photos)
            println("map ${(System.nanoTime() - started) / 1_000_000} ms, kept ${map.frames.size}/${photos.size}, connected ${map.connectedFrames}")
            builder.pieces.forEach { println("piece ${it.ids.first()}..${it.ids.last()} (${it.ids.size}) placed=${it.placed} moved %.2f m %.0f deg".format(it.movedMeters, it.turnedDegrees)) }
            val locator = RoomLocator(engine, map)
            val out = JSONArray()
            var item: DoubleArray? = null
            for (session in File(path, "diagnostics").listFiles()!!.filter { it.isDirectory && !it.name.endsWith("-map") }.sortedBy { it.name }) {
                val tracker = AlignmentTracker()
                println("== ${session.name}")
                for (line in File(session, "events.jsonl").readLines()) {
                    val e = JSONObject(line)
                    if (e.getString("event") == "reading" && !e.isNull("image")) {
                        val camera = pose(e.getJSONObject("sessionFromCamera")); val k = doubles(e.getJSONArray("k"))
                        val intrinsics = Intrinsics(k[0], k[1], k[2], k[3])
                        val r = locator.locate(engine.extract(gray(File(session, e.getString("image"))), 640, 480), intrinsics)
                        r?.let { tracker.add(SessionReading(camera, it, e.getLong("ms") * 1_000_000)) }
                        val now = tracker.current
                        val pixel = item?.let { target -> now?.let { project(intrinsics, camera.inverse().compose(it.sessionFromMap).apply(target)) } }
                        println("${e.getString("image")} in ${r?.inliers ?: 0} sup ${now?.supporting}/${now?.considered} " +
                            "T ${now?.mapFromSession?.t?.joinToString { "%.2f".format(it) }}")
                        out.put(JSONObject().put("image", "${session.name}/${e.getString("image")}").put("pixel", pixel?.let { JSONArray(it.toList()) } ?: JSONObject.NULL))
                    }
                    if (e.getString("event") == "measure" && item == null) {
                        // Same spot under the crosshair, at the distance the current policy would choose.
                        val camera = pose(e.getJSONObject("sessionFromCamera"))
                        val spot = pose(e.getJSONObject("mapFromSession")).inverse().apply(doubles(e.getJSONArray("chosen")))
                        val ray = DoubleArray(3) { spot[it] - camera.t[it] }
                        val names = e.getJSONArray("sources"); val meters = doubles(e.getJSONArray("meters"))
                        val chosen = HitPolicy.choose(meters.indices.map { HitPolicy.Sample(names.getString(it), meters[it]) })!!
                        val session3 = DoubleArray(3) { camera.t[it] + ray[it] / norm(ray) * chosen.meters }
                        item = tracker.current?.mapFromSession?.apply(session3)
                        println("item at ${item?.joinToString { "%.2f".format(it) }} using ${chosen.source} %.2f m".format(chosen.meters))
                    }
                }
            }
            File(path, "replay.json").writeText(out.toString())
        }
    }
}
