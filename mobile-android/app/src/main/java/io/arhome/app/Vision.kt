package io.arhome.app

import android.content.Context
import android.media.Image
import com.google.ar.core.Pose
import io.arhome.finder.Intrinsics
import io.arhome.finder.RigidPose
import io.arhome.finder.RoomMapBuilder
import io.arhome.finder.XFeatEngine
import io.arhome.localizer.map.PersistentMapLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import org.opencv.android.OpenCVLoader
import org.opencv.imgcodecs.Imgcodecs

fun Pose.toRigid() = RigidPose.of(translation, rotationQuaternion)
fun intrinsics(focal: FloatArray, center: FloatArray) =
    Intrinsics(focal[0].toDouble(), focal[1].toDouble(), center[0].toDouble(), center[1].toDouble())

fun Image.luma(): ByteArray {
    val plane = planes[0]; val buffer = plane.buffer.duplicate(); val out = ByteArray(width * height)
    for (y in 0 until height) {
        if (plane.pixelStride == 1) { buffer.position(y * plane.rowStride); buffer.get(out, y * width, width) }
        else for (x in 0 until width) out[y * width + x] = buffer.get(y * plane.rowStride + x * plane.pixelStride)
    }
    return out
}

/** One engine and one worker for the whole process: native inference is never run concurrently. */
object Vision {
    val worker = Executors.newSingleThreadExecutor()
    private var engine: XFeatEngine? = null
    private val progress = ConcurrentHashMap<String, String>()
    private val errors = ConcurrentHashMap<String, String>()

    /** Worker thread only. */
    fun engine(context: Context): XFeatEngine = engine ?: run {
        check(OpenCVLoader.initLocal()) { "No se pudo iniciar OpenCV" }
        fun asset(name: String) = context.assets.open(name).use { it.readBytes() }
        XFeatEngine(asset("xfeat.onnx"), asset("matcher.onnx")).also { engine = it }
    }

    fun progress(room: Room): String? = progress[room.id]
    fun error(room: Room): String? = errors[room.id]

    fun process(context: Context, room: Room) {
        if (progress.putIfAbsent(room.id, "En cola…") != null) return
        errors.remove(room.id)
        val app = context.applicationContext
        worker.execute {
            try {
                val engine = engine(app)
                val capture = PersistentMapLoader().load(room.capture)
                val pieces = org.json.JSONObject(java.io.File(room.capture, "manifest.json").readText()).getJSONArray("keyframes")
                    .let { a -> (0 until a.length()).associate { a.getJSONObject(it).getString("id") to a.getJSONObject(it).optInt("piece") } }
                val photos = capture.keyframes.mapIndexed { n, frame ->
                    progress[room.id] = "Leyendo fotos ${n + 1}/${capture.keyframes.size}"
                    val gray = Imgcodecs.imread(frame.image.absolutePath, Imgcodecs.IMREAD_GRAYSCALE)
                    try {
                        check(!gray.empty()) { "Foto ilegible: ${frame.id}" }
                        val pixels = ByteArray(gray.rows() * gray.cols()); gray.get(0, 0, pixels)
                        RoomMapBuilder.Photo(frame.id, frame.pose.toRigid(),
                            intrinsics(frame.focalLengthPixels, frame.principalPointPixels),
                            engine.extract(pixels, gray.cols(), gray.rows()), pieces[frame.id] ?: 0)
                    } finally { gray.release() }
                }
                val builder = RoomMapBuilder(engine)
                val map = builder.build(photos) { done, all -> progress[room.id] = "Uniendo fotos ${done * 100 / all} %" }
                room.saveMap(map, photos.size, builder.pieces, builder.adjustment)
            } catch (e: Throwable) {
                errors[room.id] = e.message ?: e.javaClass.simpleName
            } finally {
                progress.remove(room.id)
            }
        }
    }
}
