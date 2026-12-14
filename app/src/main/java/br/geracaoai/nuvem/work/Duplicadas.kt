package br.geracaoai.nuvem.work

import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import androidx.core.app.NotificationCompat
import androidx.work.*
import br.geracaoai.nuvem.R
import br.geracaoai.nuvem.data.*
import br.geracaoai.nuvem.tg.Td
import br.geracaoai.nuvem.tg.TgTopicos
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.TdApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Procura duplicadas no Telegram em segundo plano (continua mesmo saindo do app).
 * Só LÊ: nada é apagado do Telegram nem do celular.
 * 1) resposta rápida pela lista que o app já tem guardada; 2) atualiza a lista do Telegram; 3) confere de novo.
 */
object Duplicadas {
    const val NOME = "duplicadas"
    private const val NOTIF = 47
    private const val NOTIF_FIM = 49
    private const val ARQ = "duplicadas.json"
    private const val MAX_GRUPOS = 2000

    data class Grupo(val nome: String, val tipo: String, val copias: Int, val bytesSobra: Long, val pastas: List<String>)
    data class Resumo(
        val quando: Long, val lidos: Int, val fotos: Int, val videos: Int, val arquivos: Int, val bytes: Long,
        val grupos: List<Grupo>, val totalGrupos: Int, val completo: Boolean,
        /** "" = todo o backup; senão o grupo/tópico escolhido. */
        val onde: String = "",
    ) {
        val sobra get() = fotos + videos + arquivos
        val texto: String get() {
            if (sobra == 0) return "Nenhuma duplicada: $lidos itens conferidos."
            val p = ArrayList<String>()
            if (fotos > 0) p += "$fotos foto" + if (fotos == 1) "" else "s"
            if (videos > 0) p += "$videos vídeo" + if (videos == 1) "" else "s"
            if (arquivos > 0) p += "$arquivos arquivo" + if (arquivos == 1) "" else "s"
            return "${p.joinToString(", ")} a mais (${formatSize(bytes)}), em $totalGrupos " +
                (if (totalGrupos == 1) "arquivo repetido" else "arquivos repetidos") + ". $lidos itens conferidos."
        }
    }

    val estado = MutableStateFlow<String?>(null)
    val rodando = MutableStateFlow(false)
    val resultado = MutableStateFlow<Resumo?>(null)

    /** Chave da última escolha de grupo/tópico (TgTopicos.lembrar). */
    const val CHAVE_TOPICO = "duplicadas"

    /** [onde] null = todo o backup (como sempre foi); senão só as fotos e vídeos daquele grupo/tópico, lidos do Telegram. */
    fun iniciar(c: Context, onde: EscolhaTopico? = null) {
        rodando.value = true
        estado.value = "Começando…"
        val dados = if (onde == null) Data.EMPTY else Data.Builder().putLong("chat", onde.chatId).putInt("topico", onde.topicoId)
            .putString("chatTitulo", onde.chatTitulo).putString("topicoNome", onde.topicoNome).build()
        WorkManager.getInstance(c).enqueueUniqueWork(NOME, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<DuplicadasWorker>().setInputData(dados).build())
    }

    /** DupItem direto da mensagem do Telegram (só foto e vídeo): id único do arquivo, tamanho, nome, data, prévia e w/h. */
    fun dupDaMensagem(m: TdApi.Message): DupItem? {
        if (TgTopicos.mimeMidia(m) == null) return null
        val ci = Repo.toCloud(m) ?: return null
        if (!TopicoLogica.ehFotoOuVideo(ci.mime)) return null
        val r = Repo.remoteOf(m)
        var fina: ByteArray? = null; var w = 0; var h = 0
        val mini = r?.mini ?: ci.mini
        if (mini != null && mini.isNotEmpty()) runCatching {
            val bmp = BitmapFactory.decodeByteArray(mini, 0, mini.size)
            if (bmp != null) try { w = bmp.width; h = bmp.height; fina = Phash.deBitmap(bmp, Phash.FINO) } finally { bmp.recycle() }
        }
        val original = ci.folder == ORIGINALS_FOLDER || Meta.parse(Repo.captionOf(m))?.original == true
        return DupItem(m.id, m.chatId, ci.name, ci.mime, ci.size, ci.taken, m.date, ci.folder, ci.hash,
            r?.uniqueId?.ifBlank { null } ?: ci.uniqueId, original, fina, w, h)
    }

    fun cancelar(c: Context) {
        WorkManager.getInstance(c).cancelUniqueWork(NOME)
        rodando.value = false
        estado.value = "Busca parada."
    }

    /** Mostra a última busca salva (ao abrir o app de novo). */
    fun carregar(c: Context) {
        if (resultado.value != null) return
        resultado.value = runCatching { ler(File(c.filesDir, ARQ).readText()) }.getOrNull()
    }

    fun nomePasta(folder: String) = when (folder) {
        ORIGINALS_FOLDER -> "Originais"
        "" -> "Sem pasta"
        else -> folder
    }

    fun resumir(plan: DupPlan, lidos: Int, completo: Boolean, onde: String = ""): Resumo {
        val sobra = plan.delete
        val grupos = plan.grupos.take(MAX_GRUPOS).map { g ->
            val p = g.principal
            Grupo(p.name.ifBlank { "(sem nome)" }, if (p.isVideo) "vídeo" else if (p.isPhoto) "foto" else "arquivo",
                g.fica.size + g.sobra.size, g.bytesSobra, (g.fica + g.sobra).map { nomePasta(it.folder) }.distinct())
        }
        return Resumo(System.currentTimeMillis(), lidos, sobra.count { it.isPhoto && !it.isOriginal }, sobra.count { it.isVideo },
            sobra.count { it.isDoc || it.isOriginal }, plan.deleteBytes, grupos, plan.grupos.size, completo, onde)
    }

    fun salvar(c: Context, r: Resumo) {
        val o = JSONObject().put("quando", r.quando).put("lidos", r.lidos).put("fotos", r.fotos).put("videos", r.videos)
            .put("arquivos", r.arquivos).put("bytes", r.bytes).put("totalGrupos", r.totalGrupos).put("completo", r.completo).put("onde", r.onde)
            .put("grupos", JSONArray().apply {
                r.grupos.forEach { g -> put(JSONObject().put("n", g.nome).put("t", g.tipo).put("c", g.copias).put("b", g.bytesSobra).put("p", JSONArray(g.pastas))) }
            })
        runCatching { File(c.filesDir, ARQ).writeText(o.toString()) }
    }

    private fun ler(s: String): Resumo {
        val o = JSONObject(s)
        val a = o.optJSONArray("grupos") ?: JSONArray()
        val gs = (0 until a.length()).map { i ->
            val g = a.getJSONObject(i); val p = g.optJSONArray("p") ?: JSONArray()
            Grupo(g.optString("n"), g.optString("t"), g.optInt("c"), g.optLong("b"), (0 until p.length()).map { p.getString(it) })
        }
        return Resumo(o.optLong("quando"), o.optInt("lidos"), o.optInt("fotos"), o.optInt("videos"), o.optInt("arquivos"),
            o.optLong("bytes"), gs, o.optInt("totalGrupos", gs.size), o.optBoolean("completo", true), o.optString("onde", ""))
    }

    internal fun notificarFim(c: Context, texto: String) {
        val n = NotificationCompat.Builder(c, Backup.CHANNEL).setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Duplicadas").setContentText(texto)
            .setStyle(NotificationCompat.BigTextStyle().bigText(texto)).setAutoCancel(true).build()
        runCatching { c.getSystemService(NotificationManager::class.java)?.notify(NOTIF_FIM, n) }
    }

    internal fun notifId() = NOTIF

    // ---- apagar as cópias a mais (só pelo botão, depois de confirmar) ----
    const val NOME_APAGAR = "duplicadas_apagar"
    private const val ARQ_APAGAR = "duplicadas_apagar.json"
    val apagando = MutableStateFlow(false)

    private const val ARQ_APAGAR_TOPICO = "duplicadas_apagar_topico"

    /**
     * Guarda quais mensagens são cópias a mais (a mais antiga de cada arquivo nunca entra aqui).
     * [soEstas] = busca num grupo/tópico escolhido: apagar só essas mensagens, sem mexer no índice do backup no Telegram.
     */
    fun salvarApagar(c: Context, sobra: List<DupItem>, soEstas: Boolean = false) {
        val a = JSONArray(); sobra.forEach { a.put(JSONArray().put(it.chatId).put(it.msgId).put(it.size)) }
        runCatching { File(c.filesDir, ARQ_APAGAR).writeText(a.toString()) }
        runCatching { val f = File(c.filesDir, ARQ_APAGAR_TOPICO); if (soEstas) f.writeText("1") else f.delete() }
    }

    fun apagarSoEstas(c: Context): Boolean = File(c.filesDir, ARQ_APAGAR_TOPICO).exists()

    /** Apaga do Telegram SÓ as mensagens da lista (as cópias a mais), em pedaços de 100, esperando o limite do Telegram. */
    suspend fun apagarMensagens(sobra: List<DupItem>, prog: (Int, Int) -> Unit): Int {
        var feitos = 0; val total = sobra.size
        for ((chat, itens) in sobra.groupBy { it.chatId }) {
            for (pedaco in itens.map { it.msgId }.distinct().chunked(100)) {
                var tentativas = 0
                while (true) {
                    try { Td.send(TdApi.DeleteMessages(chat, pedaco.toLongArray(), true), 30_000); break }
                    catch (e: CancellationException) { throw e }
                    catch (e: br.geracaoai.nuvem.tg.TdException) {
                        val s = floodWaitSeconds(e.message) ?: if (e.code == 429) 5 else null
                        if (s == null || ++tentativas > 5) throw e
                        kotlinx.coroutines.delay((s + 1) * 1000L)
                    }
                }
                runCatching { Db.forgetMessages(chat, pedaco) }
                feitos += pedaco.size
                prog(feitos, total)
            }
        }
        return feitos
    }

    fun lerApagar(c: Context): List<DupItem> = runCatching {
        val a = JSONArray(File(c.filesDir, ARQ_APAGAR).readText())
        (0 until a.length()).map { i -> val x = a.getJSONArray(i)
            DupItem(x.getLong(1), x.getLong(0), "", "", x.optLong(2), 0, 0, "", "", "", false) }
    }.getOrDefault(emptyList())

    fun iniciarApagar(c: Context) {
        apagando.value = true
        estado.value = "Apagando as cópias a mais…"
        WorkManager.getInstance(c).enqueueUniqueWork(NOME_APAGAR, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<ApagarDuplicadasWorker>().build())
    }

    fun cancelarApagar(c: Context) {
        WorkManager.getInstance(c).cancelUniqueWork(NOME_APAGAR)
        apagando.value = false
        estado.value = "Parou de apagar. Procure de novo para ver o que ainda sobrou."
    }

    internal fun terminouDeApagar(c: Context, n: Int, bytes: Long) {
        runCatching { File(c.filesDir, ARQ_APAGAR).delete() }
        runCatching { File(c.filesDir, ARQ_APAGAR_TOPICO).delete() }
        runCatching { File(c.filesDir, ARQ).delete() }
        resultado.value = null
    }
}

class ApagarDuplicadasWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    private fun info(t: String) = ForegroundInfo(Duplicadas.notifId(), NotificationCompat.Builder(applicationContext, Backup.CHANNEL)
        .setSmallIcon(R.drawable.ic_stat).setContentTitle("Apagando duplicadas").setContentText(t)
        .addAction(0, "Parar", Tarefas.acao(applicationContext, Duplicadas.NOME_APAGAR))
        .setOngoing(true).setOnlyAlertOnce(true).setSilent(true).setProgress(1, 0, true).build(),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    override suspend fun getForegroundInfo() = info("Preparando…")

    override suspend fun doWork(): Result {
        runCatching { setForeground(info("Preparando…")) }
        val keep = KeepAlive(applicationContext).also { it.acquire() }
        try {
            val sobra = Duplicadas.lerApagar(applicationContext)
            if (sobra.isEmpty()) { Duplicadas.estado.value = "Nada para apagar. Procure as duplicadas de novo."; return Result.success() }
            Td.init(applicationContext)
            if (!Td.awaitReady(60_000)) { Duplicadas.estado.value = "Sem conexão com o Telegram. Tente de novo."; return Result.success() }
            val bytes = sobra.sumOf { it.size.coerceAtLeast(0) }
            var ultimo = 0L
            val progresso: (Int, Int) -> Unit = { d, t ->
                val msg = "Apagando $d de $t cópias a mais…"
                Duplicadas.estado.value = msg
                val agora = System.currentTimeMillis()
                if (agora - ultimo > 800) { ultimo = agora; runCatching { setForegroundAsync(info(msg)) } }
            }
            // busca num grupo/tópico escolhido: apaga só aquelas mensagens; todo o backup: o caminho de sempre
            val n = if (Duplicadas.apagarSoEstas(applicationContext)) Duplicadas.apagarMensagens(sobra, progresso)
                else Repo.deleteDuplicates(DupPlan(emptyList(), sobra), progresso)
            ActionLog.add("duplicadas", "Apagou $n cópias a mais no Telegram (ficou a mais antiga de cada).", n, bytes)
            Duplicadas.terminouDeApagar(applicationContext, n, bytes)
            val fim = "Pronto: $n cópias a mais apagadas (${formatSize(bytes)}). Ficou a mais antiga de cada arquivo."
            Duplicadas.estado.value = fim
            Duplicadas.notificarFim(applicationContext, fim)
            return Result.success()
        } catch (e: CancellationException) {
            Duplicadas.estado.value = "Parou de apagar. Procure de novo para ver o que ainda sobrou."
            throw e
        } catch (e: Exception) {
            DiagLog.log("DUPLICADAS", "apagar falhou", e)
            Duplicadas.estado.value = "Não terminou de apagar: ${e.message ?: "erro"}. Procure de novo e apague o que sobrou."
            return Result.success()
        } finally { keep.release(); Duplicadas.apagando.value = false }
    }
}

class DuplicadasWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    private fun info(t: String) = ForegroundInfo(Duplicadas.notifId(), NotificationCompat.Builder(applicationContext, Backup.CHANNEL)
        .setSmallIcon(R.drawable.ic_stat).setContentTitle("Procurando duplicadas").setContentText(t)
        .addAction(0, "Parar", Tarefas.acao(applicationContext, Duplicadas.NOME))
        .setOngoing(true).setOnlyAlertOnce(true).setSilent(true).setProgress(1, 0, true).build(),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    override suspend fun getForegroundInfo() = info("Preparando…")

    private var ultimo = 0L
    private fun aviso(t: String) {
        Duplicadas.estado.value = t
        val agora = System.currentTimeMillis()
        if (agora - ultimo > 800) { ultimo = agora; runCatching { setForegroundAsync(info(t)) } }
    }

    /** Lê a lista guardada no app e acha as repetidas (rápido: não baixa nada). */
    private fun conferir(completo: Boolean): Duplicadas.Resumo {
        val chats = Prefs.allKnownChats()
        val total = Db.contarParaDuplicadas(chats)
        val itens = ArrayList<DupItem>(total)
        Db.cadaParaDuplicadas(chats) { ci ->
            if (isStopped) throw CancellationException("parado")
            // só foto e vídeo
            if (ci.mime.startsWith("image/") || ci.mime.startsWith("video/")) itens += paraDup(ci)
            if (itens.size % 500 == 0) aviso("Conferindo ${itens.size} de $total…")
        }
        aviso("Comparando ${itens.size} fotos, vídeos e arquivos…")
        val plano = Dedup.plan(itens)
        Duplicadas.salvarApagar(applicationContext, plano.delete)
        return Duplicadas.resumir(plano, itens.size, completo)
    }

    private fun paraDup(ci: CloudItem): DupItem {
        var fina: ByteArray? = null; var w = 0; var h = 0
        val mini = ci.mini
        val midia = ci.mime.startsWith("image/") || ci.mime.startsWith("video/")
        if (midia && mini != null && mini.isNotEmpty()) runCatching {
            val bmp = BitmapFactory.decodeByteArray(mini, 0, mini.size)
            if (bmp != null) try { w = bmp.width; h = bmp.height; fina = Phash.deBitmap(bmp, Phash.FINO) } finally { bmp.recycle() }
        }
        return DupItem(ci.msgId, ci.chatId, ci.name, ci.mime, ci.size, ci.taken, 0, ci.folder, ci.hash, ci.uniqueId,
            ci.folder == ORIGINALS_FOLDER, fina, w, h)
    }

    /** Impressão digital (igual a Hash.quick): tamanho + 1º MB + último MB, lidos em pedaços do Telegram sem baixar o arquivo todo. */
    private suspend fun impressao(f: TdApi.File): String? {
        val tam = if (f.size > 0) f.size else f.expectedSize
        if (tam <= 0) return null
        val completo = f.local?.isDownloadingCompleted == true
        suspend fun ler(pos: Long, n: Int): ByteArray {
            if (n <= 0) return ByteArray(0)
            val jaTem = runCatching { Td.send(TdApi.GetFileDownloadedPrefixSize(f.id, pos), 10_000).size }.getOrDefault(0L)
            if (jaTem < n) Td.send(TdApi.DownloadFile(f.id, Uso.PRIO_FUNDO, pos, n.toLong(), true), 120_000)
            val out = java.io.ByteArrayOutputStream(n)
            var p = pos
            while (out.size() < n) {
                val d = Td.send(TdApi.ReadFilePart(f.id, p, (n - out.size()).toLong()), 30_000).data ?: break
                if (d.isEmpty()) break
                out.write(d); p += d.size
            }
            return out.toByteArray()
        }
        try {
            val janela = minOf(Hash.QUICK_WINDOW.toLong(), tam).toInt()
            val cabeca = ler(0, janela)
            if (cabeca.size != janela) return null
            if (tam <= Hash.QUICK_WINDOW) return Hash.fingerprint(tam, cabeca, ByteArray(0))
            val rabo = ler(tam - janela, janela)
            if (rabo.size != janela) return null
            return Hash.fingerprint(tam, cabeca, rabo)
        } finally {
            if (!completo) runCatching { Td.send(TdApi.DeleteFile(f.id), 15_000) }
        }
    }

    /** Só o grupo/tópico escolhido, lido direto do Telegram; mesmas regras estritas do Dedup. */
    private suspend fun conferirTopico(e: EscolhaTopico): Duplicadas.Resumo {
        val itens = ArrayList<DupItem>()
        val arquivos = HashMap<Long, TdApi.File>()
        TgTopicos.cadaMidia(e, parar = { isStopped }, aviso = { n -> aviso("Lendo ${e.rotulo}: $n fotos e vídeos…") }) { m ->
            Duplicadas.dupDaMensagem(m)?.let { d -> itens += d; Repo.remoteOf(m)?.file?.let { arquivos[d.msgId] = it } }
        }
        if (isStopped) throw CancellationException("parado")
        // Cópias enviadas de novo têm outro id no Telegram e outra data: o que prova que são iguais é o conteúdo.
        // Só para arquivos com o MESMO tamanho exato: lê 1 MB do começo e 1 MB do fim e tira a impressão digital (q:).
        // tamanho do arquivo que está no Telegram (o da legenda é o do original no celular)
        fun tamTg(d: DupItem): Long = arquivos[d.msgId]?.let { if (it.size > 0) it.size else it.expectedSize } ?: 0L
        val suspeitos = itens.filter { tamTg(it) > 0 }.groupBy { it.mime.substringBefore('/') to tamTg(it) }.values.filter { it.size >= 2 }.flatten()
        if (suspeitos.isNotEmpty()) {
            val novos = HashMap<Long, String>()
            suspeitos.forEachIndexed { k, d ->
                if (isStopped) throw CancellationException("parado")
                aviso("Conferindo o conteúdo: ${k + 1} de ${suspeitos.size}…")
                val f = arquivos[d.msgId] ?: return@forEachIndexed
                runCatching { impressao(f) }.getOrNull()?.let { novos[d.msgId] = it }
            }
            for (i in itens.indices) novos[itens[i].msgId]?.let { h -> itens[i] = itens[i].copy(conteudo = h) }
        }
        aviso("Comparando ${itens.size} fotos e vídeos…")
        val plano = Dedup.plan(itens)
        Duplicadas.salvarApagar(applicationContext, plano.delete, soEstas = true)
        return Duplicadas.resumir(plano, itens.size, true, e.rotulo)
    }

    private fun publicar(r: Duplicadas.Resumo) {
        Duplicadas.resultado.value = r
        Duplicadas.salvar(applicationContext, r)
    }

    override suspend fun doWork(): Result {
        runCatching { setForeground(info("Preparando…")) }
        val keep = KeepAlive(applicationContext).also { it.acquire() }
        try {
            val chat = inputData.getLong("chat", 0L)
            if (chat != 0L) {
                val e = EscolhaTopico(chat, inputData.getString("chatTitulo") ?: "", inputData.getInt("topico", 0), inputData.getString("topicoNome") ?: "")
                Td.init(applicationContext)
                if (!Td.awaitReady(60_000)) { Duplicadas.estado.value = "Sem conexão com o Telegram. Tente de novo."; return Result.success() }
                val r = conferirTopico(e)
                publicar(r)
                val fim = "Em ${e.rotulo}: " + r.texto + " Nada foi apagado."
                Duplicadas.estado.value = fim
                Duplicadas.notificarFim(applicationContext, fim)
                return Result.success()
            }
            // 1) resposta rápida com o que o app já sabe
            aviso("Conferindo a lista guardada…")
            val rapido = conferir(false)
            publicar(rapido)
            Duplicadas.estado.value = "Prévia: ${rapido.texto} Agora atualizando a lista do Telegram…"

            // 2) atualiza a lista com o Telegram (pega o que foi mandado de outro aparelho ou que faltava)
            var atualizou = false
            Td.init(applicationContext)
            if (Td.awaitReady(60_000)) {
                atualizou = withTimeoutOrNull(20 * 60_000L) {
                    runCatching { Repo.syncIndex { n -> aviso("Atualizando a lista do Telegram… $n itens") } }.isSuccess
                } ?: false
            }
            if (isStopped) return Result.success()

            // 3) confere de novo com a lista atualizada
            val r = conferir(atualizou)
            publicar(r)
            val fim = r.texto + (if (atualizou) "" else " (sem conseguir atualizar com o Telegram; usei a lista guardada)") +
                " Nada foi apagado."
            Duplicadas.estado.value = fim
            Duplicadas.notificarFim(applicationContext, fim)
            return Result.success()
        } catch (e: CancellationException) {
            Duplicadas.estado.value = "Busca parada."
            throw e
        } catch (e: Exception) {
            DiagLog.log("DUPLICADAS", "falhou", e)
            Duplicadas.estado.value = "Não deu: ${e.message ?: "erro"}. Toque de novo."
            return Result.success()
        } finally { keep.release(); Duplicadas.rodando.value = false }
    }
}
