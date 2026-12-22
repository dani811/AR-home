package io.arhome.finder

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** Local features ordered from strongest to weakest. */
class Features(val count: Int, val points: FloatArray, val descriptors: FloatArray) {
    init { require(points.size == count * 2 && descriptors.size == count * DIMENSION) }
    fun x(i: Int) = points[i * 2].toDouble()
    fun y(i: Int) = points[i * 2 + 1].toDouble()

    companion object { const val DIMENSION = 64 }
}

/** On-device XFeat (Apache-2.0). No network access. Calls must be serialized by the owner. */
class XFeatEngine(extractorModel: ByteArray, matcherModel: ByteArray, threads: Int = 4) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(threads) }
    private val extractor = env.createSession(extractorModel, options)
    private val matcher = env.createSession(matcherModel, options)
    private val input: FloatBuffer = ByteBuffer.allocateDirect(WIDTH * HEIGHT * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    fun extract(gray: ByteArray, width: Int, height: Int): Features {
        require(width == WIDTH && height == HEIGHT && gray.size == width * height) {
            "Se esperaba una imagen de ${WIDTH}x$HEIGHT y llegó ${width}x$height"
        }
        input.clear()
        for (b in gray) input.put((b.toInt() and 255).toFloat())
        input.rewind()
        OnnxTensor.createTensor(env, input, longArrayOf(1, 1, HEIGHT.toLong(), WIDTH.toLong())).use { tensor ->
            extractor.run(mapOf("gray" to tensor)).use { out ->
                val points = (out[0] as OnnxTensor).floatBuffer
                val scores = (out[1] as OnnxTensor).floatBuffer
                val descriptors = (out[2] as OnnxTensor).floatBuffer
                var n = 0
                while (n < scores.limit() && scores.get(n) > 0f) n++
                return Features(n, FloatArray(n * 2).also { points.get(it) },
                    FloatArray(n * Features.DIMENSION).also { descriptors.get(it) })
            }
        }
    }

    /** Mutual nearest neighbours as flat (indexA, indexB) pairs, using at most [limit] strongest features. */
    fun match(a: Features, b: Features, limit: Int = Int.MAX_VALUE): IntArray {
        val na = minOf(a.count, limit); val nb = minOf(b.count, limit)
        if (na == 0 || nb == 0) return IntArray(0)
        tensor(a, na).use { ta -> tensor(b, nb).use { tb ->
            matcher.run(mapOf("a" to ta, "b" to tb)).use { out ->
                val bestB = (out[0] as OnnxTensor).longBuffer
                val similarity = (out[1] as OnnxTensor).floatBuffer
                val bestA = (out[2] as OnnxTensor).longBuffer
                val pairs = IntArray(na * 2)
                var n = 0
                for (i in 0 until na) {
                    val j = bestB.get(i).toInt()
                    if (similarity.get(i) >= MIN_SIMILARITY && bestA.get(j) == i.toLong()) { pairs[n++] = i; pairs[n++] = j }
                }
                return pairs.copyOf(n)
            }
        } }
    }

    private fun tensor(f: Features, n: Int) = OnnxTensor.createTensor(env,
        FloatBuffer.wrap(f.descriptors, 0, n * Features.DIMENSION).slice(), longArrayOf(n.toLong(), Features.DIMENSION.toLong()))

    override fun close() { extractor.close(); matcher.close(); options.close() }

    companion object {
        const val WIDTH = 640
        const val HEIGHT = 480
        const val MIN_SIMILARITY = 0.82f
    }
}
