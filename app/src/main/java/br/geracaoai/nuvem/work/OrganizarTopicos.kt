package br.geracaoai.nuvem.work

import android.content.Context
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.core.app.NotificationCompat
import androidx.work.*
import br.geracaoai.nuvem.R
import br.geracaoai.nuvem.data.*
import br.geracaoai.nuvem.tg.Td
import br.geracaoai.nuvem.tg.TdException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.TdApi
import java.io.File
import java.io.FileOutputStream

/**
 * Deixa o grupo do jeito certo: cada foto e vídeo no tópico da PASTA de onde veio (Câmera, WhatsApp, Pamela…),
 * em álbuns de 10, como foto "aberta" (documento de imagem vira foto). Também traz o que está em Mensagens Salvas
 * e no canal antigo. Reenvia pelo próprio Telegram (sem subir de novo); só documento de imagem é baixado para
 * virar foto. A mensagem antiga só é apagada depois que a nova CHEGOU.
 */
object OrganizarTopicos {
    const val NOME = "organizar_topicos"
    val estado = MutableStateFlow<String?>(null)

    fun iniciar(c: Context) {
        WorkManager.getInstance(c).enqueueUniqueWork(NOME, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<OrganizarWorker>().setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 1, java.util.concurrent.TimeUnit.MINUTES).build())
        estado.value = "Começando…"
    }
    fun cancelar(c: Context) { WorkManager.getInstance(c).cancelUniqueWork(NOME); estado.value = null }
}

class OrganizarWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    private fun info(t: String, feito: Int, total: Int) = ForegroundInfo(44, NotificationCompat.Builder(applicationContext, Backup.CHANNEL)
        .setSmallIcon(R.drawable.ic_stat).setContentTitle("Organizando o grupo").setContentText(t).addAction(0, "Parar", Tarefas.acao(applicationContext, "organizar"))
        .setOngoing(true).setOnlyAlertOnce(true).setSilent(true).setProgress(total.coerceAtLeast(1), feito, total == 0).build(),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    override suspend fun getForegroundInfo() = info("Preparando…", 0, 0)

    private var ultimoAviso = 0L
    private fun aviso(t: String, feito: Int = 0, total: Int = 0) {
        OrganizarTopicos.estado.value = t
        val agora = System.currentTimeMillis()
        if (agora - ultimoAviso > 800) { ultimoAviso = agora; runCatching { setForegroundAsync(info(t, feito, total)) } }
    }

    override suspend fun doWork(): Result {
        runCatching { setForeground(info("Preparando…", 0, 0)) }
        val keep = KeepAlive(applicationContext).also { it.acquire() }
        try {
            Td.init(applicationContext)
            if (!Td.awaitReady(60_000)) { OrganizarTopicos.estado.value = "Telegram não conectou. Tente de novo."; return Result.success() }
            val res = Patrimonio.ultimo?.takeIf { System.currentTimeMillis() - it.quando < 20 * 60_000L }
                ?: Patrimonio.analisar(applicationContext) { aviso(it) }
            val dest = res.dest
            // SÓ COPIA. Nada é apagado: a original fica onde está (Mensagens Salvas, outros tópicos, canal antigo).
            val copiados = Copiados(applicationContext)
            val nomeTopico = res.topicos[dest] ?: emptyMap()
            // o que já existe em cada tópico (mesmo arquivo do Telegram): não copia de novo
            val noTopico = HashMap<String, HashSet<String>>()
            for (p in res.nuvem) if (p.chat == dest && (p.tipo == Peca.FOTO || p.tipo == Peca.VIDEO)) {   // arquivo (documento) no tópico não conta: tem que estar como foto/vídeo
                val t = nomeTopico[p.topico]?.lowercase() ?: continue
                val s = noTopico.getOrPut(t) { HashSet() }
                if (p.uniq.isNotBlank()) s += "u:" + p.uniq
                if (p.tipo == Peca.VIDEO || p.tipo == Peca.DOC_VIDEO) s += "v:${p.bytes}:${p.dur}"
                Patrimonio.hashDe(p)?.let { s += "h:$it" }
            }
            fun jaEsta(p: Peca, pasta: String): Boolean {
                val s = noTopico[pasta.lowercase()] ?: return false
                return (p.uniq.isNotBlank() && "u:" + p.uniq in s) || ((p.tipo == Peca.VIDEO || p.tipo == Peca.DOC_VIDEO) && "v:${p.bytes}:${p.dur}" in s) ||
                    (Patrimonio.hashDe(p)?.let { "h:$it" in s } == true)
            }
            val pastaDe = HashMap<Pair<Long, Long>, String>()
            val copiar = res.nuvem.filter { p ->
                val pasta = Patrimonio.pastaFinal(res, p) ?: return@filter false
                if (pasta == Patrimonio.PUTARIA || pasta == Topics.ORIGINAIS || pasta == Patrimonio.SEM_PASTA) return@filter false
                if (p.chat == dest && nomeTopico[p.topico].equals(pasta, true) && (p.tipo == Peca.FOTO || p.tipo == Peca.VIDEO || p.tipo == Peca.DOC)) return@filter false   // já está no tópico certo, como foto/vídeo
                if (copiados.tem(p) || jaEsta(p, pasta)) return@filter false
                pastaDe[p.chat to p.msg] = pasta; true
            }
            if (copiar.isEmpty()) { OrganizarTopicos.estado.value = "Tudo já tem cópia no tópico certo ✓ (nada foi apagado)"; return Result.success() }
            val total = copiar.size
            var feito = 0; var ok = 0; var falhou = 0
            // UM DE CADA VEZ: primeiro o que está nas Mensagens Salvas (recentes), Pamela primeiro, depois as outras pastas
            val salvas = runCatching { Localizador.mensagensSalvas() }.getOrDefault(0L)
            val ordem = copiar.sortedWith(compareBy<Peca>(
                { if (it.chat == salvas) 0 else 1 },
                { if (pastaDe[it.chat to it.msg]!!.contains("pamela", true)) 0 else 1 },
                { pastaDe[it.chat to it.msg]!!.lowercase() },
                { it.data }))
            val topicoDe = HashMap<String, Int>()
            for (p in ordem) {
                if (isStopped) { OrganizarTopicos.estado.value = "Parado: $ok copiados (nada foi apagado)"; return Result.success() }
                val pasta = pastaDe[p.chat to p.msg]!!
                val topico = topicoDe.getOrPut(pasta) { Topics.idFor(dest, pasta) }
                feito++
                val nome = nomeDe(p).ifBlank { "item ${p.msg}" }
                if (topico == 0) { falhou++; continue }
                aviso("$pasta: $feito de $total • $nome", feito, total)
                val novo = withTimeoutOrNull(40 * 60_000L) { copiarUm(dest, topico, pasta, p, "$pasta: $feito de $total • $nome") }
                limparCache()
                if (novo != null) { copiados.marcar(p); ok++ }
                else { falhou++; DiagLog.log("ORGANIZAR", "$nome → $pasta: não foi agora") }
            }
            File(applicationContext.cacheDir, "organizar").listFiles()?.forEach { it.delete() }
            Patrimonio.ultimo = null
            Localizador.esquecer()
            OrganizarTopicos.estado.value = "Pronto: $ok cópias nos tópicos certos. Nada foi apagado." +
                if (falhou > 0) " • $falhou não foram agora (toque de novo: não repete o que já foi)" else ""
            return Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) {
            OrganizarTopicos.estado.value = "Pausa: ${e.message ?: "erro"}. Continua sozinho em 1 min."
            return Result.retry()
        } finally { keep.release() }
    }

    /** Arquivos que esta tarefa baixou só para reenviar como foto/vídeo: o cache local é limpo depois (o celular não enche). */
    private val baixados = ArrayList<Int>()
    private suspend fun limparCache() {
        for (id in baixados) runCatching { Td.send(TdApi.DeleteFile(id), 15_000) }   // DeleteFile = só o arquivo local do cache do Telegram
        baixados.clear()
    }

    private fun nomeDe(p: Peca): String = p.nome.takeIf { it.isNotBlank() }
        ?: Patrimonio.metaNuvem(p.legenda)?.optString("n")?.takeIf { it.isNotBlank() }
        ?: Db.getCloud(p.chat, p.msg)?.name?.takeIf { it.isNotBlank() } ?: ""

    /** Vídeo que estava como ARQUIVO: baixa e manda como vídeo normal (abre e toca direto no Telegram). */
    private fun videoLocal(path: String, id: Long, cap: TdApi.FormattedText): TdApi.InputMessageContent? = runCatching {
        val r = android.media.MediaMetadataRetriever()
        var dur = 0; var w = 0; var h = 0; var thumb: TdApi.InputThumbnail? = null
        try {
            r.setDataSource(path)
            dur = ((r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000).toInt()
            w = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            h = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
            r.getScaledFrameAtTime(1_000_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 320)?.let { b ->
                val dir = File(applicationContext.cacheDir, "organizar").apply { mkdirs() }
                val f = File(dir, "t_$id.jpg"); FileOutputStream(f).use { b.compress(Bitmap.CompressFormat.JPEG, 85, it) }
                thumb = TdApi.InputThumbnail(TdApi.InputFileLocal(f.path), b.width, b.height); b.recycle()
            }
        } finally { runCatching { r.release() } }
        TdApi.InputMessageVideo().apply {
            video = TdApi.InputVideo().apply {
                video = TdApi.InputFileLocal(path); duration = dur; width = w; height = h; supportsStreaming = true; thumbnail = thumb
            }
            caption = cap
        }
    }.getOrNull()

    /** Conteúdo novo: foto/vídeo pelo arquivo que já está no Telegram; documento de imagem vira foto. */
    private suspend fun conteudo(p: Peca, legenda: String, rotulo: String = ""): TdApi.InputMessageContent? {
        val m = runCatching { Td.send(TdApi.GetMessage(p.chat, p.msg), 20_000) }.getOrNull() ?: return null
        val cap = TdApi.FormattedText(legenda, emptyArray())
        return when (val c = m.content) {
            is TdApi.MessagePhoto -> {
                val g = Repo.largestPhoto(c.photo) ?: return null
                val rid = g.photo.remote.id.ifBlank { return null }
                TdApi.InputMessagePhoto().apply {
                    photo = TdApi.InputPhoto().apply { photo = TdApi.InputFileRemote(rid); width = g.width; height = g.height }; caption = cap
                }
            }
            is TdApi.MessageVideo -> {
                val rid = c.video.video.remote.id.ifBlank { return null }
                TdApi.InputMessageVideo().apply {
                    video = TdApi.InputVideo().apply {
                        video = TdApi.InputFileRemote(rid); duration = c.video.duration; width = c.video.width; height = c.video.height
                        supportsStreaming = c.video.supportsStreaming
                    }
                    caption = cap
                }
            }
            is TdApi.MessageDocument -> {
                val f = c.document.document
                val baixado = baixar(f, rotulo) ?: return null
                if (!baixado.local.isDownloadingCompleted || baixado.local.path.isBlank()) return null
                if (!f.local.isDownloadingCompleted) baixados += f.id   // só a cópia temporária que baixamos agora (não mexe em mensagem)
                if (p.tipo == Peca.DOC_VIDEO || c.document.mimeType.startsWith("video/")) return videoLocal(baixado.local.path, p.msg, cap)
                val jpg = paraJpeg(baixado.local.path, p.msg) ?: return null
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(jpg.path, o)
                TdApi.InputMessagePhoto().apply {
                    photo = TdApi.InputPhoto().apply { photo = TdApi.InputFileLocal(jpg.path); width = o.outWidth; height = o.outHeight }; caption = cap
                }
            }
            else -> null
        }
    }

    /** Documento de imagem → JPEG (até 2560 px, o máximo que o Telegram guarda numa foto), girado certo. */
    private fun paraJpeg(src: String, id: Long): File? = runCatching {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(src, b)
        if (b.outWidth <= 0) return null
        var amostra = 1
        while (maxOf(b.outWidth, b.outHeight) / (amostra * 2) >= 2560) amostra *= 2
        var bmp = BitmapFactory.decodeFile(src, BitmapFactory.Options().apply { inSampleSize = amostra }) ?: return null
        val graus = runCatching {
            when (android.media.ExifInterface(src).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) { 6 -> 90; 3 -> 180; 8 -> 270; else -> 0 }
        }.getOrDefault(0)
        val lado = maxOf(bmp.width, bmp.height)
        if (graus != 0 || lado > 2560) {
            val mt = Matrix(); if (lado > 2560) { val s = 2560f / lado; mt.postScale(s, s) }; if (graus != 0) mt.postRotate(graus.toFloat())
            val n = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, mt, true); if (n !== bmp) bmp.recycle(); bmp = n
        }
        val dir = File(applicationContext.cacheDir, "organizar").apply { mkdirs() }
        val out = File(dir, "f_$id.jpg")
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 93, it) }
        bmp.recycle()
        out
    }.getOrNull()

    private suspend fun esperarTodas(tmps: List<TdApi.Message?>): List<TdApi.Message?> = coroutineScope {
        tmps.map { t ->
            async {
                when {
                    t == null -> null
                    t.sendingState == null -> t
                    else -> withTimeoutOrNull(45 * 60_000L) { Td.awaitSend(t.id) }?.message
                }
            }
        }.awaitAll()
    }

    /** Copia UM item para o tópico (foto/vídeo como foto/vídeo normal; outro arquivo como arquivo). null = não foi. */
    private suspend fun copiarUm(dest: Long, topico: Int, pasta: String, p: Peca, rotulo: String): TdApi.Message? {
        if (p.tipo == Peca.DOC) return copiarDocs(dest, topico, listOf(p)).firstOrNull()
        val cont = conteudo(p, nomeDe(p), rotulo) ?: return null
        var tentativa = 0
        while (true) {
            try {
                val tmp = Td.send(TdApi.SendMessage().apply {
                    chatId = dest; topicId = Topics.topic(topico); inputMessageContent = cont
                    options = TdApi.MessageSendOptions().apply { disableNotification = true }
                }, 60_000)
                aviso("$rotulo • enviando…")
                return esperarTodas(listOf(tmp)).firstOrNull()
            } catch (e: TdException) {
                val s = Patrimonio.esperaFlood(e)
                if (s != null && tentativa++ < 8) { aviso("O Telegram pediu uma pausa de $s s…"); delay((s + 1) * 1000L); continue }
                if (tentativa++ < 2) { delay(3000); continue }
                return null
            }
        }
    }

    /** Baixa o arquivo mostrando a %; se ficar parado 2 min sem andar, desiste deste (vai para o próximo). */
    private suspend fun baixar(f: TdApi.File, rotulo: String): TdApi.File? {
        runCatching { Td.send(TdApi.DownloadFile(f.id, 32, 0, 0, false), 20_000) }.onFailure { return null }
        var ultimo = -1L; var desde = System.currentTimeMillis()
        while (!isStopped) {
            val g = runCatching { Td.send(TdApi.GetFile(f.id), 15_000) }.getOrNull()
            if (g != null) {
                if (g.local.isDownloadingCompleted && g.local.path.isNotBlank()) return g
                val tam = maxOf(g.size, g.expectedSize, 1L)
                if (g.local.downloadedSize != ultimo) { ultimo = g.local.downloadedSize; desde = System.currentTimeMillis() }
                aviso("$rotulo • baixando ${g.local.downloadedSize * 100 / tam}%")
                if (!g.local.isDownloadingActive) runCatching { Td.send(TdApi.DownloadFile(f.id, 32, 0, 0, false), 20_000) }
            }
            if (System.currentTimeMillis() - desde > 120_000) { runCatching { Td.send(TdApi.CancelDownloadFile(f.id, false), 5_000) }; return null }
            delay(1000)
        }
        return null
    }

    /** Manda o álbum (até 10) no tópico; devolve a mensagem nova de cada item (null = não foi). */
    private suspend fun enviarAlbum(dest: Long, topico: Int, pasta: String, lote: List<Peca>): List<TdApi.Message?> {
        // legenda limpa: só o nome do arquivo (sem a ficha #nuvem nem hashtags)
        val conts = ArrayList<TdApi.InputMessageContent?>()
        for (p in lote) { aviso("$pasta: preparando ${nomeDe(p)}…"); conts += conteudo(p, nomeDe(p)) }
        val validos = lote.indices.filter { conts[it] != null }
        val out = MutableList<TdApi.Message?>(lote.size) { null }
        if (validos.isEmpty()) return out
        var tentativa = 0
        while (true) {
            try {
                val tmps: List<TdApi.Message?> = if (validos.size == 1) listOf(Td.send(TdApi.SendMessage().apply {
                    chatId = dest; topicId = Topics.topic(topico); inputMessageContent = conts[validos[0]]
                    options = TdApi.MessageSendOptions().apply { disableNotification = true }
                }, 60_000))
                else Td.send(TdApi.SendMessageAlbum().apply {
                    chatId = dest; topicId = Topics.topic(topico); inputMessageContents = validos.map { conts[it]!! }.toTypedArray()
                    options = TdApi.MessageSendOptions().apply { disableNotification = true }
                }, 90_000).messages.toList()
                val chegaram = esperarTodas(tmps)
                validos.forEachIndexed { k, i -> out[i] = chegaram.getOrNull(k) }
                return out
            } catch (e: TdException) {
                val s = Patrimonio.esperaFlood(e)
                if (s != null && tentativa++ < 8) { aviso("O Telegram pediu uma pausa de $s s…"); delay((s + 1) * 1000L); continue }
                if (tentativa++ < 2) { delay(3000); continue }
                return out
            }
        }
    }

    /** Arquivos que não são foto (PDF, vídeo em arquivo…): copia como estão para o tópico certo. */
    private suspend fun copiarDocs(dest: Long, topico: Int, lote: List<Peca>): List<TdApi.Message?> {
        val out = MutableList<TdApi.Message?>(lote.size) { null }
        for ((chat, doChat) in lote.withIndex().groupBy { it.value.chat }) {
            var tentativa = 0
            while (true) {
                try {
                    val r = Td.send(TdApi.ForwardMessages().apply {
                        chatId = dest; topicId = Topics.topic(topico); fromChatId = chat; messageIds = doChat.map { it.value.msg }.toLongArray()
                        options = TdApi.MessageSendOptions().apply { disableNotification = true }; sendCopy = true; removeCaption = true
                    }, 60_000)
                    val ms = esperarTodas(r.messages.toList())
                    doChat.forEachIndexed { k, iv -> out[iv.index] = ms.getOrNull(k) }
                    break
                } catch (e: TdException) {
                    val s = Patrimonio.esperaFlood(e)
                    if (s != null && tentativa++ < 8) { aviso("O Telegram pediu uma pausa de $s s…"); delay((s + 1) * 1000L); continue }
                    break
                }
            }
        }
        return out
    }

}

/** O que já foi copiado (chat:mensagem de origem): nunca copia duas vezes. */
class Copiados(c: Context) {
    private val p = c.getSharedPreferences("copiados_topicos", Context.MODE_PRIVATE)
    private val set = HashSet(p.getStringSet("k", emptySet()) ?: emptySet())
    private fun k(x: Peca) = if (x.tipo == Peca.DOC_VIDEO) "v2:${x.chat}:${x.msg}" else "${x.chat}:${x.msg}"
    fun tem(x: Peca) = k(x) in set
    fun marcar(x: Peca) { set += k(x); p.edit().putStringSet("k", HashSet(set)).apply() }
}
