package io.arhome.app

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.Build
import android.os.SystemClock
import com.google.ar.core.ArCoreApk
import io.arhome.finder.RigidPose
import io.arhome.finder.RoomMap
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/** Opt-in log. It never leaves the phone by itself: it only goes inside the ZIP the user exports. */
class DiagnosticSession private constructor(private val directory: File, mode: String) {
    private val started = SystemClock.elapsedRealtime()
    private val file = File(directory, "events.jsonl")
    private var images = 0
    private var bytes = 0L

    init { log("start", "mode" to mode, "at" to Instant.now().toString()) }

    /** Values may be numbers, text, booleans, arrays, poses or null. A failing log must never break the app. */
    @Synchronized
    fun log(event: String, vararg values: Pair<String, Any?>) {
        if (bytes > MAX_BYTES) return
        runCatching {
            val o = JSONObject().put("ms", SystemClock.elapsedRealtime() - started).put("event", event)
            for ((key, value) in values) o.put(key, encode(value))
            val line = o.toString() + "\n"
            bytes += line.length
            file.appendText(line)
        }
    }

    /** Keeps the exact image the recognizer saw, so the reading can be repeated on a computer. Worker thread. */
    @Synchronized
    fun image(gray: ByteArray, width: Int, height: Int): String? {
        if (images >= MAX_IMAGES) return null
        return runCatching {
            val nv21 = gray.copyOf(width * height * 3 / 2).also { it.fill(128.toByte(), width * height) }
            val out = ByteArrayOutputStream()
            YuvImage(nv21, ImageFormat.NV21, width, height, null).compressToJpeg(Rect(0, 0, width, height), 90, out)
            "%03d.jpg".format(images).also { File(directory, it).writeBytes(out.toByteArray()); images++ }
        }.getOrNull()
    }

    /** A new file each time the camera opens. Only the last mapping session keeps its video, because of the size. */
    fun recordingFile(): File {
        directory.parentFile?.listFiles().orEmpty().filter { it != directory }.forEach { old ->
            old.listFiles().orEmpty().filter { it.extension == "mp4" }.forEach { it.delete() }
        }
        return generateSequence(1) { it + 1 }.map { File(directory, "recording-$it.mp4") }.first { !it.exists() }
    }

    companion object {
        private const val MAX_BYTES = 4_000_000L
        private const val MAX_IMAGES = 80
        private const val MAX_SESSIONS = 8
        @Volatile private var active: DiagnosticSession? = null

        fun start(context: Context, room: Room, mode: String): DiagnosticSession? {
            active = null
            if (!enabled(context)) return null
            return runCatching {
                val base = room.diagnostics.apply { mkdirs() }
                base.listFiles().orEmpty().sortedByDescending { it.name }.drop(MAX_SESSIONS - 1).forEach { it.deleteRecursively() }
                val directory = File(base, "${System.currentTimeMillis()}-$mode").apply { check(mkdirs()) }
                DiagnosticSession(directory, mode).also { active = it }
            }.getOrNull()
        }

        fun enabled(context: Context) = preferences(context).getBoolean("diagnostics", false)
        fun enable(context: Context, on: Boolean) = preferences(context).edit().putBoolean("diagnostics", on).apply()
        /** Off by default and only together with the diagnostics. */
        fun recording(context: Context) = enabled(context) && preferences(context).getBoolean("recording", false)
        fun record(context: Context, on: Boolean) = preferences(context).edit().putBoolean("recording", on).apply()
        private fun preferences(context: Context) = context.getSharedPreferences("app", Context.MODE_PRIVATE)

        internal fun crash(thread: Thread, error: Throwable) {
            active?.log("crash", "thread" to thread.name, "stack" to error.stackTraceToString().take(12_000))
        }

        private fun encode(value: Any?): Any = when (value) {
            null -> JSONObject.NULL
            is RigidPose -> JSONObject().put("r", encode(value.r)).put("t", encode(value.t))
            is DoubleArray -> JSONArray().apply { value.forEach { put(encode(it)) } }
            is FloatArray -> JSONArray().apply { value.forEach { put(encode(it)) } }
            is List<*> -> JSONArray().apply { value.forEach { put(encode(it)) } }
            is Float -> encode(value.toDouble())
            is Double -> if (value.isFinite()) Math.round(value * 1e5) / 1e5 else value.toString()
            is Number, is Boolean -> value
            else -> value.toString()
        }

        /** Phone, versions, map quality, items and results in one file. */
        fun report(context: Context, room: Room): JSONObject {
            val app = context.packageManager.getPackageInfo(context.packageName, 0)
            fun version(name: String) = runCatching { context.packageManager.getPackageInfo(name, 0).versionName }.getOrNull()
            val out = JSONObject().put("reportVersion", 1).put("createdAt", Instant.now().toString())
                .put("app", app.versionName)
                .put("phone", "${Build.MANUFACTURER} ${Build.MODEL}").put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT)
                .put("arcore", version("com.google.ar.core") ?: JSONObject.NULL)
                .put("arcoreAvailability", runCatching { ArCoreApk.getInstance().checkAvailability(context).name }.getOrDefault("?"))
                .put("cores", Runtime.getRuntime().availableProcessors())
            if (room.hasMap) runCatching {
                val map = RoomMap.load(room.mapFile)
                out.put("map", JSONObject().put("outdated", room.outdated).put("pieces", room.pieces).put("adjustment", room.adjustment ?: JSONObject.NULL).put("points", JSONObject().apply { map.frames.forEach { put(it.id, it.pointCount) } }))
            }.onFailure { out.put("mapError", it.message) }
            out.put("items", JSONArray(room.items().map {
                JSONObject().put("id", it.id).put("name", it.name).put("note", it.note).put("position", encode(it.position)).put("savedAt", it.savedAt)
            }))
            out.put("trials", JSONArray(room.trials().map {
                JSONObject().put("item", it.itemId).put("success", it.success).put("miss", it.miss).put("seconds", it.seconds).put("at", it.at)
            }))
            // Also covers native crashes, which the Java handler cannot see.
            if (Build.VERSION.SDK_INT >= 30) runCatching {
                val manager = context.getSystemService(ActivityManager::class.java)
                out.put("exits", JSONArray(manager.getHistoricalProcessExitReasons(null, 0, 8).map {
                    JSONObject().put("at", it.timestamp).put("reason", it.reason).put("status", it.status).put("text", it.description ?: "")
                }))
            }
            return out
        }
    }
}

class ArHomeApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val system = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            DiagnosticSession.crash(thread, error)
            system?.uncaughtException(thread, error)
        }
    }
}
