package io.arhome.app

import android.content.Context
import io.arhome.finder.RoomMap
import io.arhome.finder.RoomMapBuilder
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

/** Position in metres, in the coordinate frame of its room map. */
data class StoredItem(val id: String, val name: String, val note: String, val position: DoubleArray, val savedAt: Long)

/** [miss] is the user's own estimate of how far the circle was, empty on success. */
data class Trial(val itemId: String, val success: Boolean, val seconds: Double, val at: Long, val miss: String = "")

/** Everything stays in app-private storage. Nothing is uploaded. */
class Room(val directory: File) {
    val id: String get() = directory.name
    val capture = File(directory, "capture")
    val mapFile = File(directory, "map.bin")
    val diagnostics = File(directory, "diagnostics")
    private val infoFile = File(directory, "room.json")
    private val itemsFile = File(directory, "items.json")
    private val trialsFile = File(directory, "trials.json")

    val hasCapture get() = File(capture, "manifest.json").isFile
    val hasMap get() = mapFile.isFile
    val name: String get() = info().optString("name", "Habitación")
    val createdAt: Long get() = info().optLong("createdAt")
    /** Connected photos and total photos, or null before processing. */
    val quality: Pair<Int, Int>? get() = info().takeIf { it.has("photos") }?.let { it.getInt("connected") to it.getInt("photos") }

    /** Maps made by an older version improve by processing the same photos again. Saved items keep their position. */
    val outdated get() = hasMap && hasCapture && info().optInt("mapVersion", 1) < RoomMapBuilder.VERSION
    val unplaced get() = info().optInt("unplaced")
    val adjustment: JSONObject? get() = info().optJSONObject("adjustment")
    val videoBytes get() = diagnostics.walkTopDown().filter { it.extension == "mp4" }.sumOf { it.length() }
    val pieces: JSONArray get() = info().optJSONArray("pieces") ?: JSONArray()
    val weakPhotos: List<File> get() = info().optJSONArray("weak")?.let { a ->
        List(a.length()) { File(capture, "images/${a.getString(it)}.jpg") }.filter { it.isFile }
    }.orEmpty()

    private fun info() = runCatching { JSONObject(infoFile.readText()) }.getOrDefault(JSONObject())

    fun create(name: String) {
        check(directory.mkdirs() || directory.isDirectory)
        write(infoFile, JSONObject().put("name", name).put("createdAt", System.currentTimeMillis()).toString())
    }

    /** [captured] counts every photo taken; those that could not be placed are not in the map. */
    fun saveMap(map: RoomMap, captured: Int, pieces: List<RoomMapBuilder.Piece>, adjustment: RoomMapBuilder.Adjustment? = null) {
        // Photos move a little when the map improves, and what the user saved among them moves along.
        val carried = if (hasMap) runCatching { val older = RoomMap.load(mapFile); items().map { it.copy(position = map.carry(older, it.position)) } }.getOrNull() else null
        map.save(mapFile)
        if (!carried.isNullOrEmpty()) save(carried)
        write(infoFile, info().put("photos", captured).put("unplaced", captured - map.frames.size)
            .put("pieces", JSONArray(pieces.map { JSONObject().put("photos", JSONArray(it.ids)).put("placed", it.placed)
                .put("moved", it.movedMeters).put("turned", it.turnedDegrees) })).put("connected", map.connectedFrames)
            .put("adjustment", adjustment?.let { JSONObject().put("applied", it.applied).put("links", it.links)
                .put("beforePx", if (it.before.isNaN()) JSONObject.NULL else it.before).put("afterPx", if (it.after.isNaN()) JSONObject.NULL else it.after).put("maxMove", it.maxMoveMeters) })
            .put("mapVersion", RoomMapBuilder.VERSION).put("weak", JSONArray(map.weakFrames)).toString())
    }

    fun thumbnail(itemId: String) = File(directory, "item-$itemId.jpg")

    fun items(): List<StoredItem> = array(itemsFile).map {
        val p = it.getJSONArray("position")
        StoredItem(it.getString("id"), it.getString("name"), it.optString("note"), DoubleArray(3, p::getDouble), it.getLong("savedAt"))
    }

    fun save(items: List<StoredItem>) = write(itemsFile, JSONArray(items.map {
        JSONObject().put("id", it.id).put("name", it.name).put("note", it.note)
            .put("position", JSONArray(it.position.toList())).put("savedAt", it.savedAt)
            .put("source", "ARCORE_HIT_TEST+XFEAT_JOINT_PNP_V1")
    }).toString())

    fun remove(item: StoredItem) { save(items().filter { it.id != item.id }); thumbnail(item.id).delete() }

    fun trials(): List<Trial> = array(trialsFile).map {
        Trial(it.getString("item"), it.getBoolean("success"), it.getDouble("seconds"), it.getLong("at"), it.optString("miss"))
    }

    fun add(trial: Trial) = write(trialsFile, JSONArray((trials() + trial).map {
        JSONObject().put("item", it.itemId).put("success", it.success).put("seconds", it.seconds).put("at", it.at).put("miss", it.miss)
    }).toString())

    /** With a [report], the diagnostic sessions travel in the same ZIP. */
    fun export(output: OutputStream, report: JSONObject? = null) = ZipOutputStream(output).use { zip ->
        if (report != null) {
            zip.putNextEntry(ZipEntry("diagnostics/report.json"))
            zip.write(report.toString(2).toByteArray()); zip.closeEntry()
            diagnostics.walkTopDown().filter { it.isFile }.forEach { file ->
                zip.putNextEntry(ZipEntry("diagnostics/" + file.relativeTo(diagnostics).invariantSeparatorsPath))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        capture.walkTopDown().filter { it.isFile }.forEach { file ->
            zip.putNextEntry(ZipEntry(file.relativeTo(capture).invariantSeparatorsPath))
            file.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
        }
    }

    private fun array(file: File): List<JSONObject> {
        if (!file.isFile) return emptyList()
        val a = JSONArray(file.readText())
        return List(a.length()) { a.getJSONObject(it) }
    }

    private fun write(file: File, text: String) {
        val pending = File(file.path + ".tmp")
        pending.writeText(text)
        check(pending.renameTo(file)) { "No se pudo guardar ${file.name}" }
    }
}

class RoomStore(context: Context) {
    private val base = File(context.filesDir, "rooms").apply { mkdirs() }

    fun rooms() = base.listFiles().orEmpty().filter { File(it, "room.json").isFile }.map(::Room).sortedByDescending { it.createdAt }
    fun room(id: String) = Room(File(base, UUID.fromString(id).toString()))
    fun newRoom(name: String) = Room(File(base, UUID.randomUUID().toString())).apply { create(name) }
    fun delete(room: Room) = room.directory.deleteRecursively()

    /** Imports a capture ZIP exported by this app or by the previous localizer. */
    fun import(name: String, input: InputStream): Room {
        // room.json is written last: until then the room is invisible to the rest of the app.
        val room = Room(File(base, UUID.randomUUID().toString()))
        try {
            val root = room.capture.canonicalPath + File.separator
            ZipInputStream(input.buffered()).use { zip ->
                generateSequence { zip.nextEntry }.forEach { entry ->
                    if (entry.name.startsWith("diagnostics/")) return@forEach
                    val target = File(room.capture, entry.name).canonicalFile
                    require((target.path + File.separator).startsWith(root)) { "ZIP no válido" }
                    if (entry.isDirectory) target.mkdirs() else {
                        target.parentFile?.mkdirs()
                        target.outputStream().use { zip.copyTo(it) }
                    }
                }
            }
            require(room.hasCapture) { "El ZIP no contiene un mapa de AR Home" }
            room.create(name)
            return room
        } catch (e: Exception) {
            delete(room)
            throw e
        }
    }
}
