package io.arhome.app

import android.app.Activity
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.arhome.finder.AlignmentTracker
import io.arhome.finder.RoomLocator
import io.arhome.finder.RoomMap
import io.arhome.finder.SessionReading
import io.arhome.finder.distance
import java.util.concurrent.Callable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Import, process, localize and open the screens with the Android native libraries. ARCore itself needs a real phone. */
@RunWith(AndroidJUnit4::class)
class FinderSmokeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun importsProcessesAndFindsAStoredPlace() {
        val store = RoomStore(context)
        val room = instrumentation.context.assets.open("synthetic-depth-map.zip").use { store.import("Prueba", it) }
        try {
            Vision.process(context, room)
            val deadline = SystemClock.elapsedRealtime() + 240_000
            while (Vision.progress(room) != null && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(250)
            assertNull(Vision.error(room))
            assertTrue("map not written", room.hasMap)

            val map = RoomMap.load(room.mapFile)
            assertEquals("a good capture must stay whole", 20, map.frames.size)
            val aligned = Vision.worker.submit(Callable {
                val locator = RoomLocator(Vision.engine(context), map)
                val tracker = AlignmentTracker()
                listOf(2, 7, 12, 17).forEachIndexed { n, index ->
                    val frame = map.frames[index]
                    locator.locate(frame.features, frame.k)?.let { tracker.add(SessionReading(frame.mapFromCamera, it, n * 1_000_000_000L)) }
                }
                tracker.current
            }).get()
            assertNotNull("no agreement on known geometry", aligned)
            val place = doubleArrayOf(0.1, 0.1, -2.0)
            assertTrue(distance(aligned!!.mapFromSession.apply(place), place) < 0.05)

            val item = StoredItem("a", "Taladro", "Cajón de en medio", place, 1L)
            room.save(listOf(item))
            assertEquals("Taladro", room.items().single().name)

            // Diagnostics: off by default, and an exported report must not break importing the map again.
            assertNull(DiagnosticSession.start(context, room, "find"))
            DiagnosticSession.enable(context, true)
            val log = DiagnosticSession.start(context, room, "find")!!
            log.log("reading", "pose" to aligned.mapFromSession, "nothing" to null, "bad" to Double.NaN)
            assertEquals("000.jpg", log.image(ByteArray(640 * 480), 640, 480))
            val zip = java.io.ByteArrayOutputStream().also { room.export(it, DiagnosticSession.report(context, room)) }.toByteArray()
            val names = java.util.zip.ZipInputStream(zip.inputStream()).use { z -> generateSequence { z.nextEntry }.map { it.name }.toList() }
            assertTrue(names.contains("diagnostics/report.json")); assertTrue(names.any { it.endsWith("events.jsonl") })
            assertEquals(1, names.count { it == "manifest.json" })
            val copy = store.import("Copia", zip.inputStream())
            assertTrue(copy.hasCapture); assertTrue(!copy.diagnostics.exists()); store.delete(copy)

            // Off unless asked for, and it cannot be on without the diagnostics.
            assertTrue(!DiagnosticSession.recording(context))
            DiagnosticSession.record(context, true); assertTrue(DiagnosticSession.recording(context))
            DiagnosticSession.enable(context, false); assertTrue(!DiagnosticSession.recording(context))
            DiagnosticSession.enable(context, true); DiagnosticSession.record(context, false)

            // Processing again keeps what was saved where it was.
            Vision.process(context, room)
            val again = SystemClock.elapsedRealtime() + 240_000
            while (Vision.progress(room) != null && SystemClock.elapsedRealtime() < again) SystemClock.sleep(250)
            assertNull(Vision.error(room))
            assertTrue(distance(room.items().single().position, place) < 0.01)

            val home = open(Intent(context, HomeActivity::class.java))
            assertTrue(texts(home).contains("Prueba")); picture("home"); close(home)
            repeat(6) { step ->
                val page = open(TutorialActivity.intent(context, step = step)); SystemClock.sleep(3000)
                picture("tutorial-${step + 1}"); close(page)
            }
            // The guide over the camera: strip of the last photo while moving on, and the whole image to go back to.
            for (scene in listOf("strip", "search", "turn")) {
                val searching = scene != "strip"
                val host = open(Intent(context, HomeActivity::class.java))
                instrumentation.runOnMainSync {
                    val overlay = OverlayView(host).apply {
                        setBackgroundColor(0xFF405060.toInt())
                        ghost = android.graphics.BitmapFactory.decodeFile(java.io.File(room.capture, "images/00005.jpg").path)
                        ghostCorners = if (searching) floatArrayOf(1080f, 200f, 1080f, 2000f, 0f, 2000f, 0f, 200f)
                            else floatArrayOf(700f, 250f, 760f, 1900f, -300f, 2050f, -260f, 180f)
                        this.searching = searching
                        fit = Fit(.6, 90.0, 0.0, false)
                        coverage = sampleGrid(); heading = .3 to -12.0
                        target = coverage!!.target(.3)
                        if (scene == "turn") turnToGuide = -62.0 to 8.0
                    }
                    host.setContentView(overlay)
                }
                SystemClock.sleep(700); picture("guide-$scene"); close(host)
            }
            val detail = open(RoomActivity.intent(context, room))
            SystemClock.sleep(1000)
            assertTrue(texts(detail).contains("Taladro")); picture("room"); close(detail)
        } finally { DiagnosticSession.enable(context, false); store.delete(room) }
    }

    /** Half a walk: upper row almost done, lower row started. */
    private fun sampleGrid(): io.arhome.finder.Coverage.State {
        val grid = io.arhome.finder.Coverage()
        fun shot(id: String, column: Int, pitch: Double, x: Double) {
            val yaw = io.arhome.finder.Coverage.center(column) / 2; val tilt = Math.toRadians(pitch) / 2
            val q = floatArrayOf((Math.cos(yaw) * Math.sin(tilt)).toFloat(), (-Math.sin(yaw) * Math.cos(tilt)).toFloat(),
                (Math.sin(yaw) * Math.sin(tilt)).toFloat(), (Math.cos(yaw) * Math.cos(tilt)).toFloat())
            grid.add(id, io.arhome.finder.RigidPose.of(floatArrayOf(x.toFloat(), 0f, 0f), q))
        }
        for (c in 0 until 11) { shot("a$c", c, 0.0, 0.0); shot("b$c", c, 0.0, .3) }
        for (c in 0 until 4) { shot("c$c", c, -40.0, 0.0); if (c < 3) shot("d$c", c, -40.0, .3) }
        grid.tie("a0", "c0")
        return grid.state()
    }

    private fun open(intent: Intent): Activity = instrumentation.startActivitySync(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        .also { instrumentation.waitForIdleSync(); SystemClock.sleep(700) }

    private fun close(activity: Activity) = instrumentation.runOnMainSync { activity.finish() }

    private fun texts(activity: Activity): List<String> {
        val out = ArrayList<String>()
        fun walk(v: View) { if (v is TextView) out += v.text.toString(); if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i)) }
        instrumentation.runOnMainSync { walk(activity.window.decorView) }
        return out
    }

    private fun picture(name: String) = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand("screencap -p /sdcard/Download/arhome-$name.png")).use { it.readBytes() }
}
