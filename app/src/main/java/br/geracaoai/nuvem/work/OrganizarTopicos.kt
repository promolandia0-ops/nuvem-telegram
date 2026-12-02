package br.geracaoai.nuvem.work

import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.*
import br.geracaoai.nuvem.R
import br.geracaoai.nuvem.data.*
import br.geracaoai.nuvem.tg.Td
import br.geracaoai.nuvem.tg.TdException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import org.drinkless.tdlib.TdApi

/**
 * Organiza o que JÁ está na nuvem: copia cada foto/vídeo/arquivo (de Mensagens Salvas, do canal antigo e de
 * outros tópicos) para o tópico certo do grupo (Fotos / Vídeos / Arquivos), DENTRO do Telegram — nada é baixado
 * nem enviado de novo pelo celular. Só depois que a cópia chega, apaga a mensagem antiga (não fica repetido).
 * A pasta secreta não entra.
 */
object OrganizarTopicos {
    const val NOME = "organizar_topicos"
    /** Andamento para a tela: null = parado. */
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
        .setSmallIcon(R.drawable.ic_stat).setContentTitle("Organizando a nuvem nos tópicos").setContentText(t)
        .setOngoing(true).setOnlyAlertOnce(true).setSilent(true).setProgress(total.coerceAtLeast(1), feito, total == 0).build(),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    override suspend fun getForegroundInfo() = info("Preparando…", 0, 0)

    private fun aviso(t: String, feito: Int, total: Int) {
        OrganizarTopicos.estado.value = t
        runCatching { setForegroundAsync(info(t, feito, total)) }
    }

    override suspend fun doWork(): Result {
        runCatching { setForeground(info("Preparando…", 0, 0)) }
        // mantém o celular e o Wi-Fi acordados enquanto organiza (antes: saía do app / apagava a tela e parava)
        val keep = KeepAlive(applicationContext).also { it.acquire() }
        try {
            Td.init(applicationContext)
            if (!Td.awaitReady(60_000)) { OrganizarTopicos.estado.value = "Telegram não conectou. Tente de novo."; return Result.success() }
            aviso("Abrindo o grupo…", 0, 0)
            var dest = Repo.ensureDestination()
            dest = Topics.ensureForum(dest)
            if (!Topics.isGroup(dest)) { OrganizarTopicos.estado.value = "O destino não é um grupo com tópicos. Escolha o grupo em Ajustes."; return Result.success() }
            aviso("Lendo o que já está na nuvem…", 0, 0)
            runCatching { Repo.reconcileCloud(force = true) }
            val origens = Prefs.allKnownChats().filter { it != Prefs.secretChatId }
            // tudo, inclusive os vídeos "assistidos no Telegram" (no modo por tipo vão para Vídeos)
            val itens = origens.flatMap { Db.allForIndex(it) }
            if (itens.isEmpty()) { OrganizarTopicos.estado.value = "Nada para organizar."; return Result.success() }
            val total = itens.size
            var feito = 0; var movidos = 0; var falhas = 0
            val porTopico = LinkedHashMap<String, Int>()
            // tópico de cada tipo (cria se ainda não existir)
            val topicos = HashMap<String, Int>()
            suspend fun topico(tipo: String) = topicos.getOrPut(tipo) { Topics.idFor(dest.id, tipo) }
            // nome do tópico: por tipo (Fotos/Vídeos/Arquivos) ou pelo nome da pasta (Câmera, WhatsApp…), conforme o Ajuste
            val porTipo = Prefs2.topicosPorTipo
            fun nomeTopico(it: CloudItem): String {
                if (porTipo) return if (it.folder == ORIGINALS_FOLDER) Topics.ORIGINAIS else Topics.tipoDe(it.mime, it.name)
                // o documento-original (qualidade máxima) de cada foto vai para o tópico dos originais: a pasta mostra a foto uma vez só
                if (it.folder == ORIGINALS_FOLDER) return Topics.ORIGINAIS
                return it.folder.ifBlank { "Outros" }.take(120)
            }

            for ((chat, doChat) in itens.groupBy { it.chatId }) {
                // no próprio grupo, só o que está fora do tópico certo
                val pendentes = if (chat == dest.id) {
                    val fora = ArrayList<CloudItem>()
                    for (lote in doChat.chunked(100)) {
                        val msgs = runCatching { Td.send(TdApi.GetMessages(chat, lote.map { it.msgId }.toLongArray()), 30_000).messages }.getOrNull() ?: continue
                        for ((i, m) in msgs.withIndex()) {
                            val item = lote[i]
                            val atual = ((m?.topicId as? TdApi.MessageTopicForum)?.forumTopicId) ?: 0
                            if (m != null && atual != topico(nomeTopico(item))) fora += item
                        }
                        feito += lote.size - lote.count { l -> fora.any { it.msgId == l.msgId } }
                    }
                    fora
                } else doChat
                // na ordem em que foram enviados (do mais antigo ao mais novo), fotos e vídeos misturados (antes: todas as fotos e só depois os vídeos,
                // então os vídeos ficavam para o fim e não andavam se a tarefa parasse no meio).
                // Lotes = sequências seguidas do mesmo tópico (até 50 por vez).
                val ordem = pendentes.sortedBy { it.msgId }
                val lotes = ArrayList<Pair<String, List<CloudItem>>>()
                for (it in ordem) {
                    val t = nomeTopico(it)
                    val u = lotes.lastOrNull()
                    if (u != null && u.first == t && u.second.size < 100) lotes[lotes.size - 1] = t to (u.second + it) else lotes += t to listOf(it)
                }
                for ((tipo, loteDesc) in lotes) {
                    val alvo = topico(tipo)
                    val lote = loteDesc.sortedBy { it.msgId }
                    run {
                        if (isStopped) { OrganizarTopicos.estado.value = null; return Result.success() }
                        aviso("$tipo: ${feito + 1} a ${minOf(feito + lote.size, total)} de $total", feito, total)
                        val ok = copiar(chat, dest.id, alvo, lote.map { it.msgId })
                        val okIds = lote.map { it.msgId }.filterIndexed { i, _ -> ok.getOrNull(i) == true }
                        if (okIds.isNotEmpty()) {
                            runCatching { Td.send(TdApi.DeleteMessages(chat, okIds.toLongArray(), true), 30_000) }
                            okIds.forEach { Db.deleteCloud(chat, it) }
                        }
                        movidos += okIds.size; falhas += lote.size - okIds.size; feito += lote.size
                        porTopico[tipo] = (porTopico[tipo] ?: 0) + okIds.size
                    }
                }
            }
            aviso("Atualizando a galeria…", total, total)
            runCatching { Repo.reconcileCloud(force = true) }
            OrganizarTopicos.estado.value = "Pronto: $movidos organizados (" + porTopico.entries.joinToString(", ") { "${it.key}: ${it.value}" } + ")" +
                if (falhas > 0) " • $falhas não deram (ficaram onde estavam)" else ""
            return Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // falha no meio (rede, Telegram): continua sozinho daqui a 1 minuto, de onde parou
            OrganizarTopicos.estado.value = "Pausa: ${e.message ?: "erro"}. Continua sozinho em 1 min."
            return Result.retry()
        } finally { keep.release() }
    }

    /** Copia as mensagens para o tópico (dentro do Telegram) e espera cada cópia chegar. true = chegou. */
    private suspend fun copiar(de: Long, para: Long, topico: Int, ids: List<Long>): List<Boolean> {
        var tentativa = 0
        while (true) {
            try {
                val r = Td.send(TdApi.ForwardMessages().apply {
                    chatId = para; topicId = Topics.topic(topico); fromChatId = de; messageIds = ids.toLongArray()
                    options = TdApi.MessageSendOptions().apply { disableNotification = true }
                    sendCopy = true; removeCaption = false
                }, 60_000)
                // espera todas as cópias do lote ao mesmo tempo (antes uma por uma)
                return kotlinx.coroutines.coroutineScope {
                    r.messages.map { m ->
                        async {
                            if (m == null) false
                            else if (m.sendingState == null) true
                            else runCatching { kotlinx.coroutines.withTimeoutOrNull(180_000) { Td.awaitSend(m.id) }?.message != null }.getOrDefault(false)
                        }
                    }.map { it.await() }
                }
            } catch (e: TdException) {
                // limite do Telegram: espera o que ele pedir e tenta de novo
                val espera = Regex("""retry after (\d+)""", RegexOption.IGNORE_CASE).find(e.message ?: "")?.groupValues?.get(1)?.toLongOrNull()
                if ((e.code == 429 || espera != null) && tentativa++ < 5) { aviso("O Telegram pediu uma pausa de ${espera ?: 30} s…", 0, 0); delay(((espera ?: 30) + 1) * 1000); continue }
                if (tentativa++ < 2) { delay(3000); continue }
                return ids.map { false }
            }
        }
    }
}
