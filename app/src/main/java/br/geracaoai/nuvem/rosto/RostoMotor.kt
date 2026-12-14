package br.geracaoai.nuvem.rosto

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.nio.FloatBuffer

/** Um rosto bom (de frente, nítido, grande o bastante) já com embedding normalizado. */
class RostoDetectado(val rosto: RostoMat.Rosto, val emb: FloatArray, val nitidez: Float)

/**
 * Detector (YuNet) + embedding (SFace int8), os mesmos modelos e regras do Player Inteligente, na CPU do celular.
 * UMA instância por busca; [close] libera as sessões. OrtSession.run serve várias threads; o buffer de entrada é por thread.
 */
class RostoMotor(ctx: Context) : AutoCloseable {
    companion object {
        const val SCORE_MIN = 0.8f
        const val LARGURA_MIN = 56f
        const val ROLL_MAX = 25f
        const val YAW_MAX = 0.35f
        const val NITIDEZ_MIN = 30f
    }
    private val env = OrtEnvironment.getEnvironment()
    private val optDet = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
    private val optRec = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
    private val bufEntrada = ThreadLocal.withInitial { FloatArray(3 * RostoMat.ENTRADA * RostoMat.ENTRADA) }
    private val det = env.createSession(ctx.assets.open("face_det_yunet.onnx").use { it.readBytes() }, optDet)
    private val rec = env.createSession(ctx.assets.open("face_rec_sface_int8.onnx").use { it.readBytes() }, optRec)

    fun detectar(pix: IntArray, w: Int, h: Int): List<RostoMat.Rosto> {
        val (dados, escala) = RostoMat.letterbox(pix, w, h, bufEntrada.get())
        OnnxTensor.createTensor(env, FloatBuffer.wrap(dados), longArrayOf(1, 3, RostoMat.ENTRADA.toLong(), RostoMat.ENTRADA.toLong())).use { t ->
            det.run(mapOf(det.inputNames.first() to t)).use { r ->
                val cache = HashMap<String, FloatArray>()
                fun saida(n: String): FloatArray = cache.getOrPut(n) {
                    val fb = (r.get(n).get() as OnnxTensor).floatBuffer; FloatArray(fb.remaining()).also { fb.get(it) }
                }
                return RostoMat.decodificar(::saida, escala)
            }
        }
    }

    fun embedding(chw: FloatArray): FloatArray {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(chw), longArrayOf(1, 3, RostoMat.ALINHADO.toLong(), RostoMat.ALINHADO.toLong())).use { t ->
            rec.run(mapOf(rec.inputNames.first() to t)).use { r ->
                val fb = (r[0] as OnnxTensor).floatBuffer; val v = FloatArray(fb.remaining()); fb.get(v)
                return RostoMat.normalizar(v)
            }
        }
    }

    /** Rostos de boa qualidade (frontais, nítidos, ≥ [larguraMin] px) com embedding. */
    fun analisar(pix: IntArray, w: Int, h: Int, larguraMin: Float = LARGURA_MIN, nitidezMin: Float = NITIDEZ_MIN): List<RostoDetectado> {
        val out = ArrayList<RostoDetectado>()
        for (f in detectar(pix, w, h)) {
            if (f.score < SCORE_MIN || f.largura < larguraMin) continue
            val (roll, yaw) = RostoMat.rollYaw(f.kps)
            if (roll > ROLL_MAX || yaw > YAW_MAX) continue
            val chw = RostoMat.alinhar(pix, w, h, f.kps)
            val nit = RostoMat.nitidez(chw)
            if (nit < nitidezMin) continue
            out += RostoDetectado(f, embedding(chw), nit)
        }
        return out
    }

    fun analisar(bmp: Bitmap, larguraMin: Float = LARGURA_MIN, nitidezMin: Float = NITIDEZ_MIN): List<RostoDetectado> {
        val w = bmp.width; val h = bmp.height
        if (w <= 0 || h <= 0) return emptyList()
        val pix = IntArray(w * h); bmp.getPixels(pix, 0, w, 0, 0, w, h)
        return analisar(pix, w, h, larguraMin, nitidezMin)
    }

    override fun close() { runCatching { det.close() }; runCatching { rec.close() }; runCatching { optDet.close() }; runCatching { optRec.close() } }
}
