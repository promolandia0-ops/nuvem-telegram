package br.geracaoai.nuvem.nudez

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.nio.FloatBuffer

/**
 * Detector de nudez (NudeNet 320n, o mesmo do Player Inteligente), na CPU.
 * Classes expostas: 2 bunda, 3 peito, 4 vagina, 6 ânus, 14 pênis. Limiar 0,55 (como o organizador do Player).
 */
class Nudez(ctx: Context) : AutoCloseable {
    companion object {
        const val S = 320
        const val LIMIAR = 0.55f
        val EXPOSTAS = intArrayOf(2, 3, 4, 6, 14)
    }
    private val env = OrtEnvironment.getEnvironment()
    private val sessao: OrtSession = env.createSession(ctx.assets.open("nudenet_320n.onnx").use { it.readBytes() },
        OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) })
    private val tela = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888)
    private val px = IntArray(S * S)
    private val buf = FloatBuffer.allocate(3 * S * S)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    /** true = tem parte íntima exposta neste quadro. */
    @Synchronized
    fun exposto(frame: Bitmap): Boolean {
        val c = Canvas(tela); c.drawColor(Color.BLACK)
        val esc = S.toFloat() / maxOf(frame.width, frame.height)
        c.drawBitmap(frame, android.graphics.Rect(0, 0, frame.width, frame.height),
            android.graphics.Rect(0, 0, (frame.width * esc).toInt().coerceAtLeast(1), (frame.height * esc).toInt().coerceAtLeast(1)), paint)
        tela.getPixels(px, 0, S, 0, 0, S, S)
        val n = S * S
        buf.rewind()
        for (i in 0 until n) { val p = px[i]; buf.put(i, ((p shr 16) and 0xFF) / 255f); buf.put(n + i, ((p shr 8) and 0xFF) / 255f); buf.put(2 * n + i, (p and 0xFF) / 255f) }
        buf.rewind()
        OnnxTensor.createTensor(env, buf, longArrayOf(1, 3, S.toLong(), S.toLong())).use { t ->
            sessao.run(mapOf(sessao.inputNames.first() to t)).use { r ->
                val out = r[0] as OnnxTensor
                val a = out.info.shape[2].toInt()
                val fb = out.floatBuffer
                for (idx in EXPOSTAS) {
                    val base = (4 + idx) * a
                    for (i in 0 until a) if (fb.get(base + i) >= LIMIAR) return true
                }
            }
        }
        return false
    }

    override fun close() { runCatching { sessao.close() } }
}
