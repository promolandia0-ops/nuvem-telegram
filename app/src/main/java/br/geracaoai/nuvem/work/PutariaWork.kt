package br.geracaoai.nuvem.work

import android.content.Context
import android.content.pm.ServiceInfo
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import androidx.core.app.NotificationCompat
import androidx.work.*
import br.geracaoai.nuvem.R
import br.geracaoai.nuvem.data.*
import br.geracaoai.nuvem.nudez.Nudez
import br.geracaoai.nuvem.tg.Td
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import org.drinkless.tdlib.TdApi

/**
 * Acha os vídeos com putaria que já estão na nuvem e põe uma CÓPIA no tópico "Putaria" (o original fica onde está).
 * Cada vídeo é lido direto do Telegram em pedaços (8 quadros espalhados pelo vídeo, sem baixar o vídeo inteiro) e
 * analisado com o mesmo detector do Player Inteligente: 2+ quadros com parte íntima exposta = putaria.
 * Vídeo que ainda está no celular é lido do celular (rápido); os outros, três de cada vez.
 * Vídeo já analisado não é analisado de novo.
 */
object Putaria {
    const val NOME = "achar_putaria"
    const val TOPICO = "Putaria"
    val estado = MutableStateFlow<String?>(null)
    fun iniciar(c: Context) {
        WorkManager.getInstance(c).enqueueUniqueWork(NOME, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<PutariaWorker>().setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
        estado.value = "Começando…"
    }
    fun cancelar(c: Context) { WorkManager.getInstance(c).cancelUniqueWork(NOME); estado.value = "Parado." }
    // vídeos já analisados (pelo conteúdo, não pela mensagem: continua valendo se a mensagem mudar de tópico)
    fun visto(c: CloudItem) = Prefs.raw.getStringSet("putaria_vistos", emptySet())!!.contains(chave(c))
    @Synchronized fun marcar(c: CloudItem) { val s = HashSet(Prefs.raw.getStringSet("putaria_vistos", emptySet())!!); s += chave(c); Prefs.raw.edit().putStringSet("putaria_vistos", s).apply() }
    private fun chave(c: CloudItem) = c.hash.ifBlank { c.uniqueId.ifBlank { "${c.name}|${c.size}" } }
}

class PutariaWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    private fun info(t: String, f: Int, tot: Int) = ForegroundInfo(45, NotificationCompat.Builder(applicationContext, Backup.CHANNEL)
        .setSmallIcon(R.drawable.ic_stat).setContentTitle("Procurando putaria nos vídeos").setContentText(t).addAction(0, "Parar", Tarefas.acao(applicationContext, "putaria"))
        .setOngoing(true).setOnlyAlertOnce(true).setSilent(true).setProgress(tot.coerceAtLeast(1), f, tot == 0).build(),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    override suspend fun getForegroundInfo() = info("Preparando…", 0, 0)
    private fun aviso(t: String, f: Int, tot: Int) { Putaria.estado.value = t; runCatching { setForegroundAsync(info(t, f, tot)) } }

    /** Lê o vídeo direto do Telegram, só os pedaços que o leitor pedir (o que já veio não é pedido de novo). */
    private class TdFonte(val fileId: Int, val tamanho: Long) : MediaDataSource() {
        override fun getSize() = tamanho
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= tamanho) return -1
            val n = minOf(size.toLong(), tamanho - position).toInt()
            if (n <= 0) return 0
            return runBlocking {
                val jaTem = runCatching { Td.send(TdApi.GetFileDownloadedPrefixSize(fileId, position), 10_000).size }.getOrDefault(0L)
                if (jaTem < n) Td.send(TdApi.DownloadFile(fileId, br.geracaoai.nuvem.data.Uso.PRIO_FUNDO, position, maxOf(n.toLong(), 2L shl 20), true), 120_000)
                val d = Td.send(TdApi.ReadFilePart(fileId, position, n.toLong()), 30_000).data ?: ByteArray(0)
                System.arraycopy(d, 0, buffer, offset, d.size); d.size
            }
        }
        override fun close() {}
    }

    /** Conta quadros com parte íntima exposta (para em 2). [quadros] pontos espalhados pelo vídeo. */
    private fun expostos(mmr: MediaMetadataRetriever, det: Nudez, quadros: Int): Int {
        val dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        if (dur <= 0) return 0
        var n = 0
        for (k in 0 until quadros) {
            val t = dur * (2 * k + 1) / (2 * quadros)
            val bmp = runCatching { mmr.getScaledFrameAtTime(t * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 640, 640) }.getOrNull() ?: continue
            try { if (det.exposto(bmp)) n++ } finally { bmp.recycle() }
            if (n >= 2) break
        }
        return n
    }

    override suspend fun doWork(): Result {
        runCatching { setForeground(info("Preparando…", 0, 0)) }
        val keep = KeepAlive(applicationContext).also { it.acquire() }
        var det: Nudez? = null
        try {
            Td.init(applicationContext)
            if (!Td.awaitReady(60_000)) { Putaria.estado.value = "Telegram não conectou. Tente de novo."; return Result.success() }
            var dest = Repo.ensureDestination(); dest = Topics.ensureForum(dest)
            if (!Topics.isGroup(dest)) { Putaria.estado.value = "O destino não é um grupo com tópicos."; return Result.success() }
            val topico = Topics.idFor(dest.id, Putaria.TOPICO)
            if (topico == 0) { Putaria.estado.value = "Não consegui criar o tópico Putaria."; return Result.success() }
            val origens = Prefs.allKnownChats().filter { it != Prefs.secretChatId }
            val todos = origens.flatMap { Db.allForIndex(it) }.filter { it.isVideo && it.folder != ORIGINALS_FOLDER }
                .distinctBy { it.hash.ifBlank { "${it.chatId}:${it.msgId}" } }.filter { !Putaria.visto(it) }
            if (todos.isEmpty()) { Putaria.estado.value = "Nenhum vídeo novo para analisar."; return Result.success() }

            // Rápido como o Player Inteligente: o vídeo que ainda está no celular é lido do próprio celular (sem internet).
            aviso("Procurando os vídeos no celular…", 0, todos.size)
            val locais = runCatching { LocalMedia.all(applicationContext).filter { it.mime.startsWith("video/") } }.getOrDefault(emptyList())
            val porCaminho = locais.associateBy { it.path }
            val porNomeTamanho = locais.associateBy { it.name to it.size }
            fun noCelular(v: CloudItem): android.net.Uri? =
                (v.path.takeIf { it.isNotBlank() }?.let { porCaminho[it] } ?: porNomeTamanho[v.name to v.size])?.takeIf { it.size == v.size }?.uri
            // primeiro os do celular (resultado em segundos), depois os que só estão na nuvem
            val videos = todos.sortedBy { if (noCelular(it) != null) 0 else 1 }
            val doCelular = videos.count { noCelular(it) != null }

            val detector = Nudez(applicationContext).also { det = it }
            val feitos = java.util.concurrent.atomic.AtomicInteger(0)
            val achados = java.util.concurrent.atomic.AtomicInteger(0)
            val parar = java.util.concurrent.atomic.AtomicBoolean(false)
            // vários ao mesmo tempo: enquanto um espera a internet, outro está sendo analisado
            val vagas = Semaphore(2)
            coroutineScope {
                for (v in videos) {
                    vagas.acquire()
                    // enquanto o "Organizar" estiver copiando, espera (os dois disputam o limite de envios do Telegram)
                    while (!isStopped && runCatching { WorkManager.getInstance(applicationContext).getWorkInfosForUniqueWork(OrganizarTopicos.NOME).get().any { it.state == WorkInfo.State.RUNNING } }.getOrDefault(false)) {
                        aviso("Esperando o Organizar terminar…", feitos.get(), videos.size); delay(30_000)
                    }
                    if (br.geracaoai.nuvem.data.Uso.vendo) {
                        aviso("Pausado enquanto você vê a foto/vídeo", feitos.get(), videos.size)
                        br.geracaoai.nuvem.data.Uso.esperarLivre(600_000) { isStopped || parar.get() }
                    }
                    if (isStopped || parar.get()) { vagas.release(); break }
                    launch(Dispatchers.IO) {
                        try {
                            val local = noCelular(v)
                            var n = 0
                            val mmr = MediaMetadataRetriever()
                            var fileId = 0
                            try {
                                if (local != null) {
                                    mmr.setDataSource(applicationContext, local)
                                    n = expostos(mmr, detector, 8)
                                } else {
                                    val msg = runCatching { Repo.message(v) }.getOrNull()
                                    val f = msg?.let { Repo.fileOf(it) }
                                    val tam = f?.let { maxOf(it.size, it.expectedSize).toLong() } ?: 0L
                                    if (f != null && tam > 0) {
                                        fileId = f.id
                                        mmr.setDataSource(TdFonte(f.id, tam))
                                        n = expostos(mmr, detector, 6)
                                    }
                                }
                            } catch (_: Exception) {
                            } finally {
                                runCatching { mmr.release() }
                                // o pedaço baixado só para analisar sai do celular
                                if (fileId != 0) runCatching { Td.send(TdApi.DeleteFile(fileId), 15_000) }
                            }
                            if (n >= 2) {
                                // CÓPIA no tópico Putaria (o original fica no tópico dele); sem legenda para não duplicar na galeria do app
                                val ok = runCatching {
                                    val r = Td.send(TdApi.ForwardMessages().apply {
                                        chatId = dest.id; topicId = Topics.topic(topico); fromChatId = v.chatId; messageIds = longArrayOf(v.msgId)
                                        options = TdApi.MessageSendOptions().apply { disableNotification = true }
                                        sendCopy = true; removeCaption = true
                                    }, 60_000)
                                    r.messages.firstOrNull() != null
                                }.getOrDefault(false)
                                if (ok) achados.incrementAndGet()
                            }
                            Putaria.marcar(v)
                            val f = feitos.incrementAndGet()
                            aviso("Analisando: $f de ${videos.size} • ${achados.get()} com putaria" + if (f <= doCelular) " • do celular" else " • da nuvem", f, videos.size)
                        } finally { vagas.release() }
                    }
                }
            }
            if (isStopped) { Putaria.estado.value = "Parado: ${feitos.get()} de ${videos.size} analisados, ${achados.get()} com putaria."; return Result.success() }
            Putaria.estado.value = "Pronto: ${videos.size} vídeos analisados, ${achados.get()} copiados para o tópico Putaria."
            return Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) {
            Putaria.estado.value = "Parou: ${e.message ?: "erro"}. Toque de novo para continuar de onde parou."
            return Result.success()
        } finally { runCatching { det?.close() }; keep.release() }
    }
}
