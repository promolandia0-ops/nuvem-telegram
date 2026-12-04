package br.geracaoai.nuvem.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import br.geracaoai.nuvem.R
import br.geracaoai.nuvem.data.CloudItem
import br.geracaoai.nuvem.data.Db
import br.geracaoai.nuvem.data.Prefs
import br.geracaoai.nuvem.data.Repo
import br.geracaoai.nuvem.data.RestoreLogic
import br.geracaoai.nuvem.data.RestoreStore
import br.geracaoai.nuvem.tg.Td
import br.geracaoai.nuvem.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object Restore {
    const val UNIQUE = "nuvem_restore"
    const val CHANNEL = "restore"
    const val ACTION_CANCEL = "br.geracaoai.nuvem.RESTORE_CANCEL"
    const val NOTIF_ID = 43
    @Volatile var cancelled = false
      private set

    /** Pausado: a fila fica guardada e continua de onde parou. */
    val pausado = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** Cancelado ou pausado: o que está baixando para agora. */
    val parando: Boolean get() = cancelled || pausado.value

    fun pausar(c: Context) {
        pausado.value = true
        RestoreStore.pausado = true
        try { WorkManager.getInstance(c).cancelUniqueWork(UNIQUE) } catch (_: Exception) {}
        RestoreStore.save(RestoreStore.loadOr().map { if (it.state == "running") it.copy(state = "pending") else it })
        try { c.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) } catch (_: Exception) {}
        andamento.value = null
    }

    fun continuar(c: Context) {
        pausado.value = false
        RestoreStore.pausado = false
        start(c)
    }

    /** Andamento pra barra dentro do app. null = nada restaurando. */
    data class Andamento(val feitos: Int, val total: Int, val nome: String, val pct: Int, val esperando: Boolean = false)
    val andamento = kotlinx.coroutines.flow.MutableStateFlow<Andamento?>(null)

    fun cancel(c: Context) {
        cancelled = true
        pausado.value = false; RestoreStore.pausado = false
        try { WorkManager.getInstance(c).cancelUniqueWork(UNIQUE) } catch (_: Exception) {}
        try {
            RestoreStore.load()
            RestoreStore.save(RestoreLogic.cancelQueue(RestoreStore.loadOr()))
        } catch (_: Exception) {}
        try { c.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) } catch (_: Exception) {}
        try { c.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID + 1) } catch (_: Exception) {}
        andamento.value = null
    }


    fun ensureChannel(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(CHANNEL, "Restaurar", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Progresso da restauração em segundo plano"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    fun isRunning(c: Context): Boolean = try {
        WorkManager.getInstance(c).getWorkInfosForUniqueWork(UNIQUE).get().any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED }
    } catch (_: Exception) { false }

    fun enqueue(c: Context, items: List<CloudItem>) {
        if (items.isEmpty()) return
        cancelled = false
        pausado.value = false; RestoreStore.pausado = false
        RestoreStore.load()
        RestoreStore.enqueue(items.map { RestoreLogic.fromCloud(it) })
        val l = RestoreStore.loadOr()
        andamento.value = Andamento(RestoreLogic.doneCount(l), l.size, "Preparando…", 0)
        // tocou em Restaurar: começa AGORA (se tinha uma tarefa travada/esperando, ela é trocada; a fila fica guardada)
        ensureChannel(c)
        WorkManager.getInstance(c).enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.REPLACE, pedido())
    }

    /** Estado no Android: RUNNING, ENQUEUED (esperando), ou null (nada). */
    fun estadoWork(c: Context): WorkInfo.State? = try {
        WorkManager.getInstance(c).getWorkInfosForUniqueWork(UNIQUE).get().map { it.state }.let { l ->
            if (WorkInfo.State.RUNNING in l) WorkInfo.State.RUNNING else if (WorkInfo.State.ENQUEUED in l || WorkInfo.State.BLOCKED in l) WorkInfo.State.ENQUEUED else null }
    } catch (_: Exception) { null }

    /** Começa já (quando ficou parado esperando na fila do Android). */
    fun forcar(c: Context) {
        cancelled = false; pausado.value = false; RestoreStore.pausado = false
        ensureChannel(c)
        val b = OneTimeWorkRequestBuilder<RestoreWorker>().setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        WorkManager.getInstance(c).enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.REPLACE, b.build())
    }

    private fun pedido() = OneTimeWorkRequestBuilder<RestoreWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        // se faltar algo, tenta de novo em 30 s (antes dobrava a espera e podia ficar horas parado)
        .setBackoffCriteria(androidx.work.BackoffPolicy.LINEAR, 30, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    fun start(c: Context) {
        cancelled = false
        if (pausado.value) return
        ensureChannel(c)
        WorkManager.getInstance(c).enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.KEEP, pedido())
    }
}

class RestoreWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    private fun notif(text: String, done: Int, total: Int): Notification {
        Restore.ensureChannel(applicationContext)
        val open = PendingIntent.getActivity(
            applicationContext, 8,
            Intent(applicationContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cancel = PendingIntent.getBroadcast(
            applicationContext, 9,
            Intent(applicationContext, RestoreReceiver::class.java).setAction(Restore.ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(applicationContext, Restore.CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(if (total > 0) "Restaurando • $done de $total" else "Restaurando")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total.coerceAtLeast(1), done, total <= 0)
            .addAction(0, "Pausar", Tarefas.acao(applicationContext, "restaurar", "pausar"))
            .addAction(0, "Cancelar", cancel)
            .build()
    }

    override suspend fun getForegroundInfo() = ForegroundInfo(Restore.NOTIF_ID, notif("Preparando…", 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    override suspend fun doWork(): Result {
        try { setForeground(getForegroundInfo()) } catch (_: Exception) {}
        if (!Td.ready) { Td.init(applicationContext); if (!Td.awaitReady()) return Result.retry() }
        Restore.pausado.value = RestoreStore.pausado
        if (Restore.parando) return Result.success()
        RestoreStore.pastasDestaVez.clear()
        RestoreStore.load()
        // o que ficou "rodando" de uma vez anterior volta pra fila
        RestoreStore.save(RestoreStore.loadOr().map { if (it.state == "running") it.copy(state = "pending") else it })
        val trava = Mutex()
        var total = RestoreStore.loadOr().size
        var done = RestoreLogic.doneCount(RestoreStore.loadOr())
        var nestaVez = 0   // só os desta vez (o "done" soma as restaurações antigas também)
        var ultimaNotif = 0L
        val atual = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Int>>()

        fun mostrar(forcar: Boolean = false) {
            val (nome, pct) = atual.values.firstOrNull() ?: ("Preparando…" to 0)
            val esperando = br.geracaoai.nuvem.data.Uso.vendo
            Restore.andamento.value = Restore.Andamento(done, total, nome, pct, esperando)
            val agora = System.currentTimeMillis()
            if (!forcar && agora - ultimaNotif < 1000) return
            ultimaNotif = agora
            val txt = if (esperando) "Esperando você fechar o vídeo/foto…" else if (atual.size > 1) "$nome • $pct% (+${atual.size - 1})" else "$nome • $pct%"
            try { setForegroundAsync(ForegroundInfo(Restore.NOTIF_ID, notif(txt, done, total), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)) } catch (_: Exception) {}
        }

        fun mudar(key: String, f: (RestoreLogic.Task) -> RestoreLogic.Task) = RestoreStore.atualizar(key, f)
        mostrar(true)

        suspend fun uma(t: RestoreLogic.Task) {
            br.geracaoai.nuvem.data.Uso.esperarLivre(parar = { Restore.parando || isStopped })
            if (Restore.parando || isStopped) return
            mudar(t.key) { it.copy(state = "running") }
            atual[t.key] = t.name to 0
            mostrar(true)
            val ci = Db.getCloud(t.chatId, t.msgId) ?: Db.anyByNameSize(t.name, t.size) ?: CloudItem(t.msgId, t.chatId, t.name, t.mime, t.size, t.taken, t.folder, t.path, "", null)
            val ok = try {
                Repo.restore(applicationContext, ci) { p ->
                    if (Restore.parando) throw CancellationException("cancel")
                    atual[t.key] = t.name to (p * 100).toInt()
                    mostrar()
                }
            } catch (e: CancellationException) {
                atual.remove(t.key)
                mudar(t.key) { if (it.state == "running") it.copy(state = "pending") else it }
                if (Restore.parando || isStopped) return else throw e
            }
            catch (e: Exception) { false }
            atual.remove(t.key)
            if (ok) {
                trava.withLock { done++; nestaVez++ }
                RestoreStore.markKeyDone(t.chatId, t.msgId)
                mudar(t.key) { it.copy(state = "done", error = "") }
            } else mudar(t.key) { cur ->
                val n = cur.attempts + 1
                val motivo = Repo.ultimoErro[t.chatId to t.msgId] ?: "Falha ao salvar no celular (espaço?)"
                br.geracaoai.nuvem.data.DiagLog.log("RESTAURAR", "${t.name}: tentativa $n falhou — $motivo")
                if (n < RestoreLogic.MAX_TRIES) cur.copy(state = "pending", attempts = n, error = motivo)
                else cur.copy(state = "failed", attempts = n, error = motivo)
            }
            mostrar()
        }

        // Ordem: fotos primeiro (das menores pras maiores, 3 de cada vez porque são leves),
        // depois vídeos e arquivos um por um, do menor pro maior.
        // A cada volta relê a fila: o que você mandou restaurar no meio do caminho entra junto.
        var rodada = 0
        while (rodada++ < 30 && !Restore.parando && !isStopped) {
            val agora = RestoreStore.loadOr()
            total = agora.size
            done = RestoreLogic.doneCount(agora)
            val pend = RestoreLogic.ordemRestaurar(agora.filter { it.state == "pending" })
            if (pend.isEmpty()) break
            val fotos = pend.filter { RestoreLogic.ehFoto(it) }
            val resto = pend.filterNot { RestoreLogic.ehFoto(it) }
            if (fotos.isNotEmpty()) {
                val fila = Channel<RestoreLogic.Task>(Channel.UNLIMITED)
                fotos.forEach { fila.trySend(it) }
                fila.close()
                coroutineScope { repeat(3) { launch { for (t in fila) { if (Restore.parando || isStopped) break; uma(t) } } } }
            }
            for (t in resto) { if (Restore.parando || isStopped) break; uma(t) }
        }
        var list: List<RestoreLogic.Task> = RestoreStore.loadOr()
        if (Restore.cancelled) { list = RestoreLogic.cancelQueue(list) }
        else list = list.map { if (it.state == "running") it.copy(state = "pending") else it }
        RestoreStore.save(list)
        RestoreStore.flush()
        Restore.andamento.value = null
        val leftover = RestoreLogic.pendingCount(list)
        val failed = RestoreLogic.failedCount(list)
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        val end = NotificationCompat.Builder(applicationContext, Restore.CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Restaurar")
            .setContentText(when {
                Restore.pausado.value -> "Restauração pausada. $nestaVez salvos agora; o resto continua quando você mandar."
                Restore.cancelled -> "Restauração cancelada. $nestaVez foram salvos no celular."
                failed > 0 && leftover == 0 -> "$nestaVez salvos no celular. $failed falharam e podem ser tentados de novo."
                leftover > 0 -> "$nestaVez salvos no celular. Ainda faltam $leftover."
                else -> "Pronto! $nestaVez ${if (nestaVez == 1) "item salvo" else "itens salvos"} no celular."
            })
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                RestoreStore.pastasDestaVez.entries.sortedByDescending { it.value }.take(6)
                    .joinToString("\n", prefix = "Onde ficaram:\n") { "• ${it.key} (${it.value})" }
                    .takeIf { RestoreStore.pastasDestaVez.isNotEmpty() } ?: "Restauração terminada."))
            .setAutoCancel(true)
            .build()
        try { nm?.notify(Restore.NOTIF_ID + 1, end) } catch (_: Exception) {}
        return if (!Restore.parando && leftover > 0) Result.retry() else Result.success()
    }
}

class RestoreReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent?) {
        if (i?.action == Restore.ACTION_CANCEL) Restore.cancel(c.applicationContext)
    }
}
