package org.ee475.tagalong.cv

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.providers.NNAPIFlags
import java.util.EnumSet
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import java.io.Closeable
import java.nio.FloatBuffer
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Person box in source-image pixels. */
class Detection(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val score: Float) {
    val cx get() = (x1 + x2) / 2f
    val cy get() = (y1 + y2) / 2f
    val w get() = x2 - x1
    val h get() = y2 - y1
}

fun iou(a: Detection, b: Detection): Float {
    val ix = max(0f, min(a.x2, b.x2) - max(a.x1, b.x1))
    val iy = max(0f, min(a.y2, b.y2) - max(a.y1, b.y1))
    val inter = ix * iy
    val u = a.w * a.h + b.w * b.h - inter
    return if (u > 0f) inter / u else 0f
}

/**
 * YOLOX-Tiny (official Megvii ONNX, 416x416) person detector. Same pre/post-processing as
 * cv-bench/bench.py YoloxDet: BGR 0-255, top-left letterbox padded with 114, grid decode
 * for strides 8/16/32, score = objectness * P(person), NMS 0.45.
 */
class YoloxDetector(
    context: Context,
    val engine: String = ENGINES[0],
    val model: String = MODELS.keys.first(),
    private val nmsIou: Float = 0.45f,
) : Closeable {
    class ModelSpec(val file: String, val threshold: Float)

    companion object {
        /** ONNX Runtime execution providers to try on the phone. Unsupported ops fall back to CPU. */
        val ENGINES = listOf("CPU", "XNNPACK", "NNAPI", "NNAPI-FP16")
        /** Official Megvii YOLOX ONNX files (Apache-2.0), both 416x416 with the same output layout.
         *  Nano uses 0.5: on the B1 video its false boxes (hands/feet up close, a clothes pile) scored 0.3-0.5. */
        val MODELS = linkedMapOf(
            "Tiny" to ModelSpec("yolox_tiny.onnx", 0.3f),
            "Nano" to ModelSpec("yolox_nano.onnx", 0.5f),
        )
    }

    val threshold: Float = MODELS.getValue(model).threshold

    private val size = 416
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputName: String
    private val gridX: FloatArray
    private val gridY: FloatArray
    private val stride: FloatArray
    private val input = FloatArray(3 * size * size)
    private val pixels = IntArray(size * size)
    private val letterbox = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(letterbox)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var output = FloatArray(0)

    /** Milliseconds of the last call, split: letterbox+convert, ONNX run, decode+NMS. */
    var lastPreMs = 0.0; private set
    var lastRunMs = 0.0; private set
    var lastPostMs = 0.0; private set
    /** Session creation time (NNAPI compiles the model here). */
    val loadMs: Double

    init {
        val bytes = context.assets.open(MODELS.getValue(model).file).use { it.readBytes() }
        val opts = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            when (engine) {
                "XNNPACK" -> {
                    // XNNPACK has its own thread pool; ORT recommends 1 intra-op thread alongside it.
                    setIntraOpNumThreads(1)
                    addXnnpack(mapOf("intra_op_num_threads" to "4"))
                }
                "NNAPI" -> { setIntraOpNumThreads(4); addNnapi() }
                "NNAPI-FP16" -> { setIntraOpNumThreads(4); addNnapi(EnumSet.of(NNAPIFlags.USE_FP16)) }
                else -> setIntraOpNumThreads(4)
            }
        }
        val t0 = System.nanoTime()
        session = env.createSession(bytes, opts)
        loadMs = (System.nanoTime() - t0) / 1e6
        inputName = session.inputNames.first()
        val gx = ArrayList<Float>(); val gy = ArrayList<Float>(); val st = ArrayList<Float>()
        for (s in intArrayOf(8, 16, 32)) {
            val n = size / s
            for (y in 0 until n) for (x in 0 until n) { gx.add(x.toFloat()); gy.add(y.toFloat()); st.add(s.toFloat()) }
        }
        gridX = gx.toFloatArray(); gridY = gy.toFloatArray(); stride = st.toFloatArray()
    }

    fun detect(bitmap: Bitmap): List<Detection> {
        val t0 = System.nanoTime()
        val w = bitmap.width
        val h = bitmap.height
        val r = min(size.toFloat() / h, size.toFloat() / w)
        canvas.drawColor(Color.rgb(114, 114, 114))
        canvas.drawBitmap(bitmap, null, RectF(0f, 0f, floor(w * r), floor(h * r)), paint)
        letterbox.getPixels(pixels, 0, size, 0, 0, size, size)
        val plane = size * size
        for (i in 0 until plane) {
            val p = pixels[i]
            input[i] = (p and 0xff).toFloat()                    // B
            input[plane + i] = ((p shr 8) and 0xff).toFloat()    // G
            input[2 * plane + i] = ((p shr 16) and 0xff).toFloat() // R
        }
        val t1 = System.nanoTime()
        val anchors = gridX.size
        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, size.toLong(), size.toLong())).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                val buf = (result[0] as OnnxTensor).floatBuffer
                if (output.size != buf.remaining()) output = FloatArray(buf.remaining())
                buf.get(output)
            }
        }
        val t2 = System.nanoTime()
        val ch = output.size / anchors  // 85 for COCO
        val cand = ArrayList<Detection>()
        for (i in 0 until anchors) {
            val o = i * ch
            val score = output[o + 4] * output[o + 5]
            if (score < threshold) continue
            val s = stride[i]
            val cx = (output[o] + gridX[i]) * s / r
            val cy = (output[o + 1] + gridY[i]) * s / r
            val bw = exp(output[o + 2]) * s / r
            val bh = exp(output[o + 3]) * s / r
            cand.add(Detection(cx - bw / 2, cy - bh / 2, cx + bw / 2, cy + bh / 2, score))
        }
        cand.sortByDescending { it.score }
        val kept = ArrayList<Detection>()
        for (d in cand) if (kept.none { iou(it, d) > nmsIou }) kept.add(d)
        val t3 = System.nanoTime()
        lastPreMs = (t1 - t0) / 1e6; lastRunMs = (t2 - t1) / 1e6; lastPostMs = (t3 - t2) / 1e6
        return kept
    }

    override fun close() {
        session.close()
    }
}
