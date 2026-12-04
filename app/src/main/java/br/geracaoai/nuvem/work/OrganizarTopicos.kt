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
        WorkManager.getInstance(c).enqueueUniqueWork(NOME, ExistingWorkPolicy.KEEP,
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
            var mover = res.nuvem.filter { Patrimonio.precisaMover(it, res.pasta[it.chat to it.msg] ?: "Outros", dest, res.topicos, res.soltas) }
            // o que está fora do grupo (Mensagens Salvas, canal antigo) e JÁ tem igual no grupo: só apaga a de fora (não duplica)
            val noGrupo = HashSet<String>()
            for (p in res.nuvem) if (p.chat == dest) {
                if (p.uniq.isNotBlank()) noGrupo += "u:" + p.uniq
                Db.getCloud(p.chat, p.msg)?.hash?.takeIf { it.isNotBlank() }?.let { noGrupo += "h:$it" }
            }
            val jaTem = mover.filter { p -> p.chat != dest && (("u:" + p.uniq) in noGrupo ||
                Db.getCloud(p.chat, p.msg)?.hash?.takeIf { it.isNotBlank() }?.let { "h:$it" in noGrupo } == true) }
            if (jaTem.isNotEmpty()) {
                aviso("Tirando ${jaTem.size} cópias de fora que já estão no grupo…")
                for ((chat, l) in jaTem.groupBy { it.chat }) for (lote in l.chunked(100)) {
                    runCatching { Td.send(TdApi.DeleteMessages(chat, lote.map { it.msg }.toLongArray(), true), 30_000) }
                        .onSuccess { Db.transaction { lote.forEach { Db.deleteCloud(it.chat, it.msg) } } }
                }
                val fora = jaTem.map { it.chat to it.msg }.toHashSet()
                mover = mover.filter { (it.chat to it.msg) !in fora }
            }
            if (mover.isEmpty()) {
                apagarTopicosVazios(dest)
                OrganizarTopicos.estado.value = "Tudo já está no lugar certo ✓"; return Result.success()
            }
            val total = mover.size
            var feito = 0; var ok = 0; var falhou = 0
            val porPasta = mover.groupBy { res.pasta[it.chat to it.msg] ?: "Outros" }
            for ((pasta, itens) in porPasta.entries.sortedBy { it.key.lowercase() }) {
                val topico = Topics.idFor(dest, pasta)
                val ordem = itens.sortedBy { Db.getCloud(it.chat, it.msg)?.taken?.takeIf { t -> t > 0 } ?: (it.data * 1000L) }
                val midia = ordem.filter { it.tipo == Peca.FOTO || it.tipo == Peca.VIDEO || it.tipo == Peca.DOC_IMAGEM }
                val docs = ordem.filter { it.tipo == Peca.DOC || it.tipo == Peca.DOC_VIDEO }
                for (lote in midia.chunked(10)) {
                    if (isStopped) { OrganizarTopicos.estado.value = "Parado: $ok organizados"; return Result.success() }
                    aviso("$pasta: ${feito + 1}–${feito + lote.size} de $total (álbum de ${lote.size})", feito, total)
                    val novos = enviarAlbum(dest, topico, pasta, lote)
                    ok += concluir(lote, novos, pasta); falhou += lote.size - novos.count { it != null }; feito += lote.size
                }
                for (lote in docs.chunked(10)) {
                    if (isStopped) { OrganizarTopicos.estado.value = "Parado: $ok organizados"; return Result.success() }
                    aviso("$pasta: arquivos ${feito + 1}–${feito + lote.size} de $total", feito, total)
                    val novos = copiarDocs(dest, topico, lote)
                    ok += concluir(lote, novos, pasta); falhou += lote.size - novos.count { it != null }; feito += lote.size
                }
            }
            aviso("Salvando o índice e tirando tópicos vazios…", total, total)
            runCatching { Repo.pushIndex(dest) }
            Patrimonio.ultimo = null
            Localizador.esquecer()
            apagarTopicosVazios(dest)
            OrganizarTopicos.estado.value = "Pronto: $ok organizados em álbuns de 10 por pasta" +
                if (falhou > 0) " • $falhou ficaram para depois (toque em Organizar de novo: não repete)" else ""
            return Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) {
            OrganizarTopicos.estado.value = "Pausa: ${e.message ?: "erro"}. Continua sozinho em 1 min."
            return Result.retry()
        } finally { keep.release() }
    }

    /** Conteúdo novo: foto/vídeo pelo arquivo que já está no Telegram; documento de imagem vira foto. */
    private suspend fun conteudo(p: Peca, legenda: String): TdApi.InputMessageContent? {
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
                val baixado = runCatching { Td.send(TdApi.DownloadFile(f.id, 1, 0, 0, true), 600_000) }.getOrNull() ?: return null
                if (!baixado.local.isDownloadingCompleted || baixado.local.path.isBlank()) return null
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
                    else -> withTimeoutOrNull(15 * 60_000L) { Td.awaitSend(t.id) }?.message
                }
            }
        }.awaitAll()
    }

    /** Manda o álbum (até 10) no tópico; devolve a mensagem nova de cada item (null = não foi). */
    private suspend fun enviarAlbum(dest: Long, topico: Int, pasta: String, lote: List<Peca>): List<TdApi.Message?> {
        val taken = Db.getCloud(lote[0].chat, lote[0].msg)?.taken?.takeIf { it > 0 } ?: (lote[0].data * 1000L)
        val legenda = Classify.shortCaption(taken, pasta)
        val conts = ArrayList<TdApi.InputMessageContent?>()
        for (p in lote) conts += conteudo(p, if (conts.none { it != null }) legenda else "")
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
                        options = TdApi.MessageSendOptions().apply { disableNotification = true }; sendCopy = true; removeCaption = false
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

    /** O que chegou: a mensagem nova herda os dados (pasta, hash, data) e a antiga é apagada. Devolve quantos. */
    private suspend fun concluir(lote: List<Peca>, novos: List<TdApi.Message?>, pasta: String): Int {
        var n = 0
        val apagar = HashMap<Long, MutableList<Long>>()
        Db.transaction {
            lote.forEachIndexed { i, p ->
                val novo = novos.getOrNull(i) ?: return@forEachIndexed
                val antigo = Db.getCloud(p.chat, p.msg)
                val r = Repo.remoteOf(novo)
                Db.deleteCloud(p.chat, p.msg)
                if (antigo != null) Db.putCloud(antigo.copy(msgId = novo.id, chatId = novo.chatId,
                    mime = if (p.tipo == Peca.DOC_IMAGEM) "image/jpeg" else antigo.mime,
                    folder = pasta,
                    mini = r?.mini ?: antigo.mini, uniqueId = r?.uniqueId ?: antigo.uniqueId))
                else Repo.toCloud(novo)?.let { Db.putCloud(it.copy(folder = pasta)) }
                apagar.getOrPut(p.chat) { ArrayList() } += p.msg
                n++
            }
        }
        for ((chat, ids) in apagar) {
            var t = 0
            while (true) {
                try { Td.send(TdApi.DeleteMessages(chat, ids.toLongArray(), true), 30_000); break }
                catch (e: TdException) { val s = Patrimonio.esperaFlood(e); if (s != null && t++ < 5) { delay((s + 1) * 1000L); continue }; break }
            }
        }
        File(applicationContext.cacheDir, "organizar").listFiles()?.forEach { it.delete() }
        Db.bump()
        return n
    }

    /** Tópicos que ficaram vazios (Fotos, Vídeos, pastas que esvaziaram) saem do grupo. Geral, Putaria e Originais ficam. */
    private suspend fun apagarTopicosVazios(dest: Long) {
        val tops = runCatching { Topics.list(dest) }.getOrDefault(emptyList())
        for (t in tops) {
            if (t.isGeneral || t.name.equals(Patrimonio.PUTARIA, true) || t.name == Topics.ORIGINAIS) continue
            val h = runCatching { Td.send(TdApi.GetForumTopicHistory(dest, t.forumTopicId, 0, 0, 5), 20_000) }.getOrNull() ?: continue
            val temConteudo = (h.messages ?: emptyArray()).any { it.content !is TdApi.MessageForumTopicCreated && it.content !is TdApi.MessageForumTopicEdited }
            if (temConteudo) continue
            runCatching { Td.send(TdApi.DeleteForumTopic(dest, t.forumTopicId), 20_000) }.onSuccess { Topics.esquecer(dest, t.name) }
        }
    }
}
