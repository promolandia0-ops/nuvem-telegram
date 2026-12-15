package br.geracaoai.nuvem.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import br.geracaoai.nuvem.R
import br.geracaoai.nuvem.data.CloudItem
import br.geracaoai.nuvem.data.Db
import br.geracaoai.nuvem.data.DiagLog
import br.geracaoai.nuvem.data.Hash
import br.geracaoai.nuvem.data.Meta
import br.geracaoai.nuvem.data.Repo
import br.geracaoai.nuvem.tg.Td
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.drinkless.tdlib.TdApi
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * "Criar cópia para TV": baixa o vídeo, converte no próprio celular para MP4 H.264 (8 bits) + AAC, até 1080p
 * (o formato que qualquer TV Samsung/LG abre por DLNA), opcionalmente deitado (girado 90°), e envia a cópia
 * para o mesmo grupo/tópico com "(TV)" no nome. O original nunca é alterado.
 */
object Converter {
    const val CANAL = "converter"
    const val NOTIF = 7401
    const val NOTIF_FIM = 7402

    fun pedir(c: Context, ci: CloudItem, girar: Int) {
        canal(c)
        WorkManager.getInstance(c).enqueueUniqueWork("converter_${ci.chatId}_${ci.msgId}", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<ConvertWorker>().addTag("converter")
                .setInputData(workDataOf("chat" to ci.chatId, "msg" to ci.msgId, "girar" to girar)).build())
    }

    fun canal(c: Context) {
        c.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CANAL, "Cópias para TV", NotificationManager.IMPORTANCE_LOW))
    }

    /** Tamanho de saída: aplica a rotação do arquivo e a escolhida, e reduz para caber em 1920×1080 (sem aumentar). */
    fun alturaSaida(w: Int, h: Int, rotacaoArquivo: Int, girar: Int): Int {
        var (ow, oh) = if (rotacaoArquivo % 180 != 0) h to w else w to h
        if (girar % 180 != 0) { val t = ow; ow = oh; oh = t }
        val longo = max(ow, oh); val curto = min(ow, oh)
        val s = min(1.0, min(1920.0 / longo, 1080.0 / curto))
        return ((oh * s) / 2).roundToInt() * 2
    }

    fun nomeCopia(nome: String): String {
        val base = nome.substringBeforeLast('.', nome)
        return "$base (TV).mp4"
    }
}

class ConvertWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    private fun notif(txt: String, pct: Int) = NotificationCompat.Builder(applicationContext, Converter.CANAL)
        .setSmallIcon(R.drawable.ic_stat).setContentTitle("Cópia para TV").setContentText(txt)
        .setOngoing(true).setOnlyAlertOnce(true).setProgress(100, pct.coerceIn(0, 100), pct < 0).build()

    override suspend fun getForegroundInfo() = ForegroundInfo(Converter.NOTIF, notif("Preparando…", -1), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    private var ultima = 0L
    private fun mostrar(txt: String, pct: Int) {
        val agora = System.currentTimeMillis(); if (agora - ultima < 1000) return; ultima = agora
        try { setForegroundAsync(ForegroundInfo(Converter.NOTIF, notif(txt, pct), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)) } catch (_: Exception) {}
    }

    private fun fim(txt: String) {
        applicationContext.getSystemService(NotificationManager::class.java)?.notify(Converter.NOTIF_FIM,
            NotificationCompat.Builder(applicationContext, Converter.CANAL).setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Cópia para TV").setContentText(txt).setStyle(NotificationCompat.BigTextStyle().bigText(txt)).setAutoCancel(true).build())
    }

    override suspend fun doWork(): Result {
        Converter.canal(applicationContext)
        try { setForeground(getForegroundInfo()) } catch (_: Exception) {}
        val chat = inputData.getLong("chat", 0); val msg = inputData.getLong("msg", 0); val girar = inputData.getInt("girar", 0)
        if (!Td.ready) { Td.init(applicationContext); if (!Td.awaitReady()) return Result.retry() }
        val ci = Db.getCloud(chat, msg) ?: run { fim("Não achei o vídeo no índice."); return Result.failure() }
        val saida = File(applicationContext.cacheDir, "tv-${chat}-${msg}.mp4")
        try {
            mostrar("Baixando ${ci.name}…", 0)
            val origem = Repo.downloadOriginal(ci, { f -> mostrar("Baixando ${ci.name}… ${(f * 100).toInt()}%", (f * 40).toInt()) })
                ?: run { fim("Não deu pra baixar ${ci.name}."); return Result.failure() }
            mostrar("Convertendo…", 40)
            converter(origem, saida, girar) { f -> mostrar("Convertendo… ${(f * 100).toInt()}%", 40 + (f * 45).toInt()) }

            // Mesmo grupo/tópico do original.
            val m = Repo.message(ci)
            val topico = (m.topicId as? TdApi.MessageTopicForum)?.forumTopicId ?: 0
            val nome = Converter.nomeCopia(ci.name)
            val hash = saida.inputStream().use { Hash.sha256(it) }
            mostrar("Enviando a cópia…", 85)
            Repo.uploadFile(saida.absolutePath, saida.length(), nome, null, { f -> mostrar("Enviando… ${(f * 100).toInt()}%", 85 + (f * 15).toInt()) },
                mime = "video/mp4", meta = Meta(hash, saida.length(), ci.taken, nome, "video/mp4", ci.folder, ""), chatId = m.chatId, topicId = topico)
            DiagLog.log("TV", "cópia para TV criada: $nome")
            fim("Pronto: \"$nome\" está no mesmo lugar do original. Transmita a cópia.")
            return Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) {
            DiagLog.log("TV", "cópia para TV falhou (${ci.name}): ${e.message}")
            fim("Não deu pra converter ${ci.name}: ${e.message?.take(160) ?: "erro"}")
            return Result.failure()
        } finally { saida.delete() }
    }

    @OptIn(UnstableApi::class)
    private suspend fun converter(entrada: String, saida: File, girar: Int, progresso: (Float) -> Unit) {
        val r = MediaMetadataRetriever()
        val (w, h, rot) = try {
            r.setDataSource(entrada)
            Triple(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0,
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0,
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0)
        } catch (_: Exception) { Triple(0, 0, 0) } finally { runCatching { r.release() } }
        val efeitos = buildList {
            // Girar 90° no sentido horário: o vídeo em pé fica deitado e ocupa a TV inteira.
            if (girar != 0) add(ScaleAndRotateTransformation.Builder().setRotationDegrees(-girar.toFloat()).build())
            // Sempre recodifica (mesmo se já for H.264): garante perfil de 8 bits e até 1080p que a TV aceita.
            add(if (w > 0 && h > 0) Presentation.createForHeight(Converter.alturaSaida(w, h, rot, girar)) else Presentation.createForHeight(1080))
        }
        saida.delete()
        withContext(Dispatchers.Main) {
            val t = Transformer.Builder(applicationContext)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .build()
            val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(File(entrada)))).setEffects(Effects(emptyList(), efeitos)).build()
            suspendCancellableCoroutine<Unit> { cont ->
                t.addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) { if (cont.isActive) cont.resume(Unit) }
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        if (cont.isActive) cont.resumeWithException(Exception("conversão: ${exportException.errorCodeName} ${exportException.message ?: ""}".trim()))
                    }
                })
                cont.invokeOnCancellation { runCatching { t.cancel() } }
                // HDR (10 bits) vira SDR: H.264 de 8 bits é o que as TVs abrem por DLNA.
                val comp = Composition.Builder(androidx.media3.transformer.EditedMediaItemSequence(item))
                    .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL).build()
                t.start(comp, saida.absolutePath)
                val ph = ProgressHolder()
                val loop = kotlinx.coroutines.MainScope().launchProgress(t, ph, progresso) { cont.isActive }
                cont.invokeOnCancellation { loop.cancel() }
            }
        }
        if (!saida.isFile || saida.length() == 0L) throw Exception("a conversão não gerou o arquivo")
    }
}

private fun kotlinx.coroutines.CoroutineScope.launchProgress(t: Transformer, ph: ProgressHolder, progresso: (Float) -> Unit, ativo: () -> Boolean) =
    launch(Dispatchers.Main) {
        while (isActive && ativo()) {
            if (t.getProgress(ph) == Transformer.PROGRESS_STATE_AVAILABLE) progresso(ph.progress / 100f)
            delay(500)
        }
    }

