package br.geracaoai.nuvem.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import br.geracaoai.nuvem.R
import br.geracaoai.nuvem.data.Dedup
import br.geracaoai.nuvem.data.DupStore
import br.geracaoai.nuvem.data.Repo
import br.geracaoai.nuvem.data.formatSize
import br.geracaoai.nuvem.tg.Td
import br.geracaoai.nuvem.ui.MainActivity

/** Busca e apaga duplicadas em segundo plano (continua com o app fechado, com notificação). */
object Dups {
    const val UNIQUE = "duplicadas"
    const val CHANNEL = "duplicadas"
    const val NOTIF_ID = 7301
    const val NOTIF_FIM = 7302

    fun ensureChannel(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Duplicadas", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Busca de fotos, vídeos e arquivos repetidos"; setShowBadge(false)
        })
    }

    private fun enqueue(c: Context, modo: String) {
        DupStore.init(c); ensureChannel(c)
        val req = OneTimeWorkRequestBuilder<DupWorker>()
            .setInputData(workDataOf("modo" to modo))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(c).enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.REPLACE, req)
    }

    /** Procura. Mostra na hora o que já está no índice do celular e confere tudo no Telegram por trás. */
    fun procurar(c: Context) {
        DupStore.init(c)
        val rapido = Repo.dupItemsFromDb()
        if (rapido.isNotEmpty()) DupStore.setGroups(Dedup.groups(rapido), preview = true, defaultSel = Dedup.defaultSelection(rapido))
        DupStore.update { it.copy(scanning = true, result = null, progress = "Conferindo no Telegram…") }
        enqueue(c, "procurar")
    }

    fun apagar(c: Context) {
        DupStore.update { it.copy(deleting = true, result = null, progress = "Apagando…") }
        enqueue(c, "apagar")
    }

    fun parar(c: Context) {
        try { WorkManager.getInstance(c).cancelUniqueWork(UNIQUE) } catch (_: Exception) {}
        DupStore.update { it.copy(scanning = false, deleting = false, progress = "", result = "Parado.") }
        try { c.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) } catch (_: Exception) {}
    }

    fun abrirApp(c: Context): PendingIntent = PendingIntent.getActivity(
        c, 31, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("abrir", "duplicadas"),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

class DupWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    private val modo get() = inputData.getString("modo") ?: "procurar"

    private fun notif(texto: String, feito: Int = 0, total: Int = 0): Notification =
        NotificationCompat.Builder(applicationContext, Dups.CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(if (modo == "apagar") "Apagando duplicadas" else "Procurando duplicadas")
            .setContentText(texto)
            .setContentIntent(Dups.abrirApp(applicationContext))
            .setOngoing(true).setOnlyAlertOnce(true)
            .setProgress(total.coerceAtLeast(1), feito, total <= 0)
            .build()

    override suspend fun getForegroundInfo() = ForegroundInfo(Dups.NOTIF_ID, notif("Preparando…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    private var ultima = 0L
    private fun mostrar(texto: String, feito: Int = 0, total: Int = 0) {
        DupStore.update { it.copy(progress = texto) }
        val agora = System.currentTimeMillis()
        if (agora - ultima < 1000) return
        ultima = agora
        try { setForegroundAsync(ForegroundInfo(Dups.NOTIF_ID, notif(texto, feito, total), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)) } catch (_: Exception) {}
    }

    private fun fim(texto: String) {
        val nm = applicationContext.getSystemService(NotificationManager::class.java) ?: return
        nm.notify(Dups.NOTIF_FIM, NotificationCompat.Builder(applicationContext, Dups.CHANNEL)
            .setSmallIcon(R.drawable.ic_stat).setContentTitle("Duplicadas").setContentText(texto)
            .setContentIntent(Dups.abrirApp(applicationContext)).setAutoCancel(true).build())
    }

    override suspend fun doWork(): Result {
        DupStore.init(applicationContext); Dups.ensureChannel(applicationContext)
        try { setForeground(getForegroundInfo()) } catch (_: Exception) {}
        if (!Td.ready) { Td.init(applicationContext); if (!Td.awaitReady()) { DupStore.update { it.copy(scanning = false, deleting = false, result = "Telegram não conectou. Tente de novo.") }; return Result.retry() } }
        return try {
            if (modo == "apagar") apagar() else procurar()
            Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            DupStore.update { it.copy(scanning = false, deleting = false, progress = "") }
            throw e
        } catch (e: Exception) {
            DupStore.update { it.copy(scanning = false, deleting = false, progress = "", result = "Erro: ${e.message ?: "falhou"}") }
            fim("Não deu pra terminar. Abra o app e tente de novo.")
            Result.failure()
        }
    }

    private suspend fun procurar() {
        mostrar("Lendo o Telegram…")
        val itens = Repo.collectDupItemsFast { n -> mostrar("Lendo… $n itens") }
        val grupos = Dedup.groups(itens)
        DupStore.setGroups(grupos, preview = false, defaultSel = Dedup.defaultSelection(itens))
        val s = DupStore.state.value
        val txt = if (grupos.isEmpty()) "Nenhuma duplicada encontrada em ${itens.size} itens."
            else "${s.copies} cópias repetidas • ${formatSize(s.wasted)} pra liberar"
        DupStore.update { it.copy(scanning = false, progress = "", result = txt) }
        fim(txt)
    }

    private suspend fun apagar() {
        val grupos = DupStore.state.value.groups
        val sel = DupStore.selected.value
        if (sel.isEmpty()) { DupStore.update { it.copy(deleting = false, progress = "", result = "Nada marcado.") }; return }
        val n = Repo.deleteSelectedDups(grupos, sel) { d, t -> mostrar("Apagando $d de $t", d, t) }
        DupStore.removeDeleted(sel)
        val txt = "Apagadas $n duplicadas. Ficou pelo menos uma cópia de cada."
        try { br.geracaoai.nuvem.data.ActionLog.add("duplicadas", txt, n, 0) } catch (_: Throwable) {}
        DupStore.update { it.copy(deleting = false, progress = "", result = txt) }
        fim(txt)
    }
}
