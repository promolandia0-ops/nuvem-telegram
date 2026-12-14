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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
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

    fun iniciar(c: Context) {
        rodando.value = true
        estado.value = "Começando…"
        WorkManager.getInstance(c).enqueueUniqueWork(NOME, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<DuplicadasWorker>().build())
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

    fun resumir(plan: DupPlan, lidos: Int, completo: Boolean): Resumo {
        val sobra = plan.delete
        val grupos = plan.grupos.take(MAX_GRUPOS).map { g ->
            val p = g.principal
            Grupo(p.name.ifBlank { "(sem nome)" }, if (p.isVideo) "vídeo" else if (p.isPhoto) "foto" else "arquivo",
                g.fica.size + g.sobra.size, g.bytesSobra, (g.fica + g.sobra).map { nomePasta(it.folder) }.distinct())
        }
        return Resumo(System.currentTimeMillis(), lidos, sobra.count { it.isPhoto && !it.isOriginal }, sobra.count { it.isVideo },
            sobra.count { it.isDoc || it.isOriginal }, plan.deleteBytes, grupos, plan.grupos.size, completo)
    }

    fun salvar(c: Context, r: Resumo) {
        val o = JSONObject().put("quando", r.quando).put("lidos", r.lidos).put("fotos", r.fotos).put("videos", r.videos)
            .put("arquivos", r.arquivos).put("bytes", r.bytes).put("totalGrupos", r.totalGrupos).put("completo", r.completo)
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
            o.optLong("bytes"), gs, o.optInt("totalGrupos", gs.size), o.optBoolean("completo", true))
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

    /** Guarda quais mensagens são cópias a mais (a mais antiga de cada arquivo nunca entra aqui). */
    fun salvarApagar(c: Context, sobra: List<DupItem>) {
        val a = JSONArray(); sobra.forEach { a.put(JSONArray().put(it.chatId).put(it.msgId).put(it.size)) }
        runCatching { File(c.filesDir, ARQ_APAGAR).writeText(a.toString()) }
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
            val n = Repo.deleteDuplicates(DupPlan(emptyList(), sobra)) { d, t ->
                val msg = "Apagando $d de $t cópias a mais…"
                Duplicadas.estado.value = msg
                val agora = System.currentTimeMillis()
                if (agora - ultimo > 800) { ultimo = agora; runCatching { setForegroundAsync(info(msg)) } }
            }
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

    private fun publicar(r: Duplicadas.Resumo) {
        Duplicadas.resultado.value = r
        Duplicadas.salvar(applicationContext, r)
    }

    override suspend fun doWork(): Result {
        runCatching { setForeground(info("Preparando…")) }
        val keep = KeepAlive(applicationContext).also { it.acquire() }
        try {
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
