package br.geracaoai.nuvem.rosto

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import br.geracaoai.nuvem.data.Repo
import br.geracaoai.nuvem.data.Uso
import br.geracaoai.nuvem.tg.Td
import kotlinx.coroutines.runBlocking
import org.drinkless.tdlib.TdApi
import java.io.File

/**
 * De onde vêm as imagens para procurar rostos, sem baixar vídeo inteiro:
 * miniatura do Telegram; foto num tamanho médio; quadros de vídeo lidos em pedaços do Telegram (MediaDataSource).
 * Só leitura: nada é enviado nem apagado do Telegram; o que foi baixado só para analisar sai do celular depois.
 */
object RostoFontes {
    const val LADO_MAX = 1280
    const val QUADRO = 640
    /** Foto mandada como arquivo: só baixa inteira até este tamanho. */
    const val DOC_MAX = 20L * 1024 * 1024

    // ---------------- decodificar ----------------

    /** Imagem (já girada pela orientação EXIF) em bitmap de software com lado maior ≤ [max]. */
    fun decodificar(src: ImageDecoder.Source, max: Int = LADO_MAX): Bitmap? = try {
        ImageDecoder.decodeBitmap(src) { dec, info, _ ->
            dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width; val h = info.size.height
            val m = maxOf(w, h)
            if (m > max) { val s = max.toFloat() / m; dec.setTargetSize((w * s).toInt().coerceAtLeast(1), (h * s).toInt().coerceAtLeast(1)) }
        }
    } catch (_: Throwable) { null }

    fun decodificarArquivo(path: String, max: Int = LADO_MAX): Bitmap? =
        decodificar(ImageDecoder.createSource(File(path)), max) ?: runCatching {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, o)
            var amostra = 1
            while (maxOf(o.outWidth, o.outHeight) / (amostra * 2) >= max) amostra *= 2
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = amostra })
        }.getOrNull()

    fun decodificarUri(c: Context, uri: Uri, max: Int = LADO_MAX): Bitmap? = decodificar(ImageDecoder.createSource(c.contentResolver, uri), max)

    /** Quadros do vídeo nos instantes [temposMs]; [cada] devolve false para parar. Os bitmaps são reciclados depois. */
    fun quadros(mmr: MediaMetadataRetriever, temposMs: List<Long>, parar: () -> Boolean = { false }, cada: (Bitmap) -> Boolean) {
        for (t in temposMs) {
            if (parar()) return
            val bmp = runCatching { mmr.getScaledFrameAtTime(t * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, QUADRO, QUADRO) }.getOrNull() ?: continue
            val seguir = try { cada(bmp) } finally { if (!bmp.isRecycled) bmp.recycle() }
            if (!seguir) return
        }
    }

    fun duracaoMs(mmr: MediaMetadataRetriever): Long =
        mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L

    // ---------------- Telegram ----------------

    /** Lê o vídeo direto do Telegram, só os pedaços que o leitor pedir (mesma técnica da busca de putaria). */
    class TdFonte(private val fileId: Int, private val tamanho: Long) : MediaDataSource() {
        override fun getSize() = tamanho
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= tamanho) return -1
            val n = minOf(size.toLong(), tamanho - position).toInt()
            if (n <= 0) return 0
            return runBlocking {
                val jaTem = runCatching { Td.send(TdApi.GetFileDownloadedPrefixSize(fileId, position), 10_000).size }.getOrDefault(0L)
                if (jaTem < n) Td.send(TdApi.DownloadFile(fileId, Uso.PRIO_FUNDO, position, maxOf(n.toLong(), 1L shl 20), true), 120_000)
                val d = Td.send(TdApi.ReadFilePart(fileId, position, n.toLong()), 30_000).data ?: ByteArray(0)
                val q = minOf(d.size, n)
                System.arraycopy(d, 0, buffer, offset, q); q
            }
        }
        override fun close() {}
    }

    /** Arquivo baixado para analisar: [meu] = fui eu que baixei (apagar depois); false = já estava no celular. */
    class Baixado(val fileId: Int, val path: String, val meu: Boolean)

    /** Baixa o arquivo inteiro (só para miniaturas e fotos pequenas/médias). */
    suspend fun baixar(f: TdApi.File, prioridade: Int = Uso.PRIO_FUNDO): Baixado? {
        val atual = runCatching { Td.send(TdApi.GetFile(f.id), 15_000) }.getOrDefault(f)
        val loc = atual.local
        if (loc != null && loc.isDownloadingCompleted && loc.path.isNotBlank() && File(loc.path).exists()) return Baixado(f.id, loc.path, false)
        val r = Td.send(TdApi.DownloadFile(f.id, prioridade, 0, 0, true), 120_000)
        val p = r.local?.path ?: ""
        return if (p.isNotBlank() && File(p).exists()) Baixado(f.id, p, true) else null
    }

    /** O que foi baixado só para analisar sai do celular (o Telegram baixa de novo se precisar). */
    suspend fun apagar(b: Baixado?) { if (b != null && b.meu) runCatching { Td.send(TdApi.DeleteFile(b.fileId), 15_000) } }

    /** Pedaços de vídeo baixados para os quadros saem também (só se o vídeo não estava todo baixado antes). */
    suspend fun apagarPedacos(fileId: Int, estavaCompleto: Boolean) { if (!estavaCompleto && fileId != 0) runCatching { Td.send(TdApi.DeleteFile(fileId), 15_000) } }

    /** Miniatura do Telegram (vídeo: a capa; foto: o tamanho pequeno ~320 px). */
    fun arquivoMiniatura(m: TdApi.Message): TdApi.File? = Repo.thumbFileOf(m)

    /** Foto: o tamanho do Telegram mais perto de [LADO_MAX] sem passar. Foto como arquivo: o arquivo, se ≤ [DOC_MAX]. */
    fun arquivoFotoMedia(m: TdApi.Message): TdApi.File? = when (val c = m.content) {
        is TdApi.MessagePhoto -> {
            val s = c.photo?.sizes ?: emptyArray()
            val i = RostoLogica.escolherTamanho(s.map { maxOf(it.width, it.height) }, LADO_MAX)
            if (i >= 0) s[i].photo else null
        }
        is TdApi.MessageDocument -> c.document?.document?.takeIf {
            (c.document.mimeType ?: "").startsWith("image/") && maxOf(it.size, it.expectedSize) in 1..DOC_MAX
        }
        else -> null
    }

    /** Arquivo do vídeo (para ler quadros em pedaços) e duração conhecida em ms (0 = descobrir). */
    fun arquivoVideo(m: TdApi.Message): Pair<TdApi.File, Long>? = when (val c = m.content) {
        is TdApi.MessageVideo -> c.video?.video?.let { it to c.video.duration * 1000L }
        is TdApi.MessageDocument -> c.document?.document?.takeIf { (c.document.mimeType ?: "").startsWith("video/") }?.let { it to 0L }
        else -> null
    }

    fun ehVideo(m: TdApi.Message): Boolean = arquivoVideo(m) != null
}
