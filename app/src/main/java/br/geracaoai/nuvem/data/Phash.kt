package br.geracaoai.nuvem.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * "Olho" para achar a MESMA foto em tamanhos/qualidades diferentes (foto do celular × foto recomprimida no Telegram × documento original).
 * Assinatura = imagem reduzida em tons de cinza, normalizada (média 0, desvio 1); semelhança = correlação (1 = idêntica).
 * Calibrado: mesma foto ≥ 0,996 (16×16); fotos diferentes ≤ 0,98 mesmo em prints parecidos.
 */
object Phash {
    const val GROSSO = 8      // para achar candidatos (a minithumbnail do Telegram é borrada)
    const val FINO = 16       // para confirmar
    const val CAND_MIN = 0.80f
    const val IGUAL_MIN = 0.990f

    /** Reduz [gray] (w×h) para n×n pela média das áreas e normaliza. */
    fun assinatura(gray: IntArray, w: Int, h: Int, n: Int): ByteArray {
        val acc = DoubleArray(n * n); val cnt = IntArray(n * n)
        for (y in 0 until h) {
            val ty = y * n / h
            for (x in 0 until w) { val k = ty * n + x * n / w; acc[k] += gray[y * w + x].toDouble(); cnt[k]++ }
        }
        val v = DoubleArray(n * n) { if (cnt[it] > 0) acc[it] / cnt[it] else 0.0 }
        val m = v.average()
        val s = sqrt(v.sumOf { (it - m) * (it - m) } / v.size).takeIf { it > 1e-6 } ?: 1.0
        // guarda em 1 byte: valor * 32 (±4 desvios)
        return ByteArray(n * n) { ((v[it] - m) / s * 32).toInt().coerceIn(-127, 127).toByte() }
    }

    fun correlacao(a: ByteArray?, b: ByteArray?): Float {
        if (a == null || b == null || a.size != b.size || a.isEmpty()) return 0f
        var s = 0.0; var sa = 0.0; var sb = 0.0
        for (i in a.indices) { val x = a[i].toDouble(); val y = b[i].toDouble(); s += x * y; sa += x * x; sb += y * y }
        if (sa <= 0 || sb <= 0) return 0f
        return (s / sqrt(sa * sb)).toFloat()
    }

    /** Chaves para achar candidatos sem comparar tudo com tudo: 4 faixas de 16 sinais da assinatura grossa. */
    fun faixas(grossa: ByteArray): IntArray {
        val out = IntArray(4)
        for (b in 0 until 4) { var k = 0; for (i in 0 until 16) if (grossa[b * 16 + i] > 0) k = k or (1 shl i); out[b] = k or (b shl 16) }
        return out
    }

    fun mesmoFormato(w1: Int, h1: Int, w2: Int, h2: Int): Boolean {
        if (w1 <= 0 || h1 <= 0 || w2 <= 0 || h2 <= 0) return true
        val a = w1.toFloat() / h1; val b = w2.toFloat() / h2
        return abs(a - b) / maxOf(a, b) < 0.035f
    }

    fun deBitmap(bmp: Bitmap, n: Int): ByteArray {
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h)
        val g = IntArray(px.size) { val p = px[it]; ((p shr 16 and 0xFF) * 299 + (p shr 8 and 0xFF) * 587 + (p and 0xFF) * 114) / 1000 }
        return assinatura(g, w, h, n)
    }

    /** Assinaturas grossa e fina de um arquivo de imagem pequeno (miniatura). */
    fun deArquivo(path: String): Pair<ByteArray, ByteArray>? = runCatching {
        val bmp = BitmapFactory.decodeFile(path) ?: return null
        try { deBitmap(bmp, GROSSO) to deBitmap(bmp, FINO) } finally { bmp.recycle() }
    }.getOrNull()

    fun deBytes(b: ByteArray?, n: Int): ByteArray? = runCatching {
        if (b == null) return null
        val bmp = BitmapFactory.decodeByteArray(b, 0, b.size) ?: return null
        try { deBitmap(bmp, n) } finally { bmp.recycle() }
    }.getOrNull()
}
