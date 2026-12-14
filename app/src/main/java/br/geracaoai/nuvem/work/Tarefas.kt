package br.geracaoai.nuvem.work

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.WorkInfo
import androidx.work.WorkManager
import br.geracaoai.nuvem.data.DiagLog
import br.geracaoai.nuvem.data.Prefs2
import br.geracaoai.nuvem.data.RestoreLogic
import br.geracaoai.nuvem.data.RestoreStore
import java.util.concurrent.TimeUnit

/**
 * Tudo que o app faz por trás, num lugar só: cada coisa que tem "começar" tem "parar"
 * (e "pausar"/"continuar" quando dá pra retomar de onde parou).
 */
object Tarefas {
    class Tarefa(
        val id: String,
        val nome: String,
        val works: List<String>,
        val parar: (Context) -> Unit,
        val pausar: ((Context) -> Unit)? = null,
        val continuar: ((Context) -> Unit)? = null,
        val pausada: () -> Boolean = { false },
        /** Rodando mesmo sem WorkManager (ex.: fila esperando). */
        val ativaExtra: () -> Boolean = { false },
        val detalhe: () -> String? = { null },
    )

    val todas: List<Tarefa> = listOf(
        Tarefa("backup", "Backup", listOf(Backup.NOW, Backup.CONTINUE),
            parar = { Backup.stop(it) }, pausar = { Backup.stop(it) }, continuar = { Backup.resume(it) },
            pausada = { Prefs2.backupPaused }),
        Tarefa("restaurar", "Restaurar", listOf(Restore.UNIQUE),
            parar = { Restore.cancel(it) }, pausar = { Restore.pausar(it) }, continuar = { Restore.continuar(it) },
            pausada = { Restore.pausado.value },
            ativaExtra = { RestoreLogic.pendingCount(RestoreStore.loadOr()) > 0 },
            detalhe = { Restore.andamento.value?.let { "${it.feitos} de ${it.total} • ${it.nome}" } }),
        Tarefa("putaria", "Busca de putaria", listOf(Putaria.NOME),
            parar = { Putaria.cancelar(it) }, continuar = { Putaria.iniciar(it) }, detalhe = { Putaria.estado.value }),
        Tarefa("organizar", "Organizar o grupo", listOf(OrganizarTopicos.NOME),
            parar = { OrganizarTopicos.cancelar(it) }, continuar = { OrganizarTopicos.iniciar(it) }, detalhe = { OrganizarTopicos.estado.value }),
        Tarefa("patrimonio", "Análise da nuvem", listOf(PatrimonioTrab.NOME),
            parar = { PatrimonioTrab.cancelar(it) }, detalhe = { PatrimonioTrab.estado.value }),
        Tarefa(Duplicadas.NOME, "Procurar duplicadas", listOf(Duplicadas.NOME),
            parar = { Duplicadas.cancelar(it) }, continuar = { Duplicadas.iniciar(it) }, detalhe = { Duplicadas.estado.value }),
        Tarefa(Duplicadas.NOME_APAGAR, "Apagar duplicadas", listOf(Duplicadas.NOME_APAGAR),
            parar = { Duplicadas.cancelarApagar(it) }, detalhe = { Duplicadas.estado.value }),
        Tarefa(BuscaRosto.NOME, "Buscar por rosto", listOf(BuscaRosto.NOME),
            parar = { BuscaRosto.cancelar(it) }, detalhe = { BuscaRosto.estado.value }),
        Tarefa("assistidos", "Assistidos → nuvem", listOf(WatchedSync.NOW),
            parar = { WatchedSync.stop(it) }, pausar = { WatchedSync.stop(it) },
            continuar = { Prefs2.watchedPaused = false; WatchedSync.runNow(it, true) }, pausada = { Prefs2.watchedPaused }),
        Tarefa("mega", "Trazer do MEGA", listOf(br.geracaoai.nuvem.mega.MegaImport.WORK),
            parar = { br.geracaoai.nuvem.mega.MegaImport.stop(it); WorkManager.getInstance(it).cancelUniqueWork(br.geracaoai.nuvem.mega.MegaImport.WORK + "_later") }),
        Tarefa("apps", "Excluir apps", listOf(Uninstall.WORK), parar = { Uninstall.cancel(it) }),
    )

    fun porId(id: String) = todas.firstOrNull { it.id == id }

    /** Está rodando agora (ou na fila pra rodar)? */
    fun rodando(c: Context, t: Tarefa): Boolean = try {
        val wm = WorkManager.getInstance(c)
        t.works.any { n -> wm.getWorkInfosForUniqueWork(n).get(2, TimeUnit.SECONDS).any { it.state == WorkInfo.State.RUNNING } } || t.ativaExtra()
    } catch (_: Exception) { false }

    fun estado(c: Context, t: Tarefa): String = try {
        val wm = WorkManager.getInstance(c)
        val st = t.works.flatMap { n -> wm.getWorkInfosForUniqueWork(n).get(2, TimeUnit.SECONDS) }.map { it.state }
        when {
            t.pausada() -> "Pausado"
            WorkInfo.State.RUNNING in st -> "Rodando"
            WorkInfo.State.ENQUEUED in st || WorkInfo.State.BLOCKED in st -> "Na fila (esperando internet/condição)"
            t.ativaExtra() -> "Esperando começar"
            else -> "Parado"
        }
    } catch (e: Exception) { "?" }

    fun parar(c: Context, id: String) { porId(id)?.let { DiagLog.log("TAREFA", "parar ${it.nome}"); runCatching { it.parar(c) } } }
    fun pausar(c: Context, id: String) { porId(id)?.let { t -> DiagLog.log("TAREFA", "pausar ${t.nome}"); runCatching { (t.pausar ?: t.parar)(c) } } }
    fun continuar(c: Context, id: String) { porId(id)?.let { t -> DiagLog.log("TAREFA", "continuar ${t.nome}"); runCatching { t.continuar?.invoke(c) } } }

    /** Para tudo que está rodando por trás. */
    fun pararTudo(c: Context) {
        DiagLog.log("TAREFA", "parar tudo")
        todas.forEach { t -> runCatching { if (t.pausar != null) t.pausar.invoke(c) else t.parar(c) } }
    }

    const val ACAO = "br.geracaoai.nuvem.TAREFA"

    /** Botão "Parar"/"Pausar" pra notificação. [oque] = parar | pausar | continuar. */
    fun acao(c: Context, id: String, oque: String = "parar"): PendingIntent = PendingIntent.getBroadcast(
        c, (id + oque).hashCode(),
        Intent(c, TarefaReceiver::class.java).setAction(ACAO).putExtra("id", id).putExtra("oque", oque),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

class TarefaReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent?) {
        if (i?.action != Tarefas.ACAO) return
        val id = i.getStringExtra("id") ?: return
        when (i.getStringExtra("oque")) {
            "pausar" -> Tarefas.pausar(c.applicationContext, id)
            "continuar" -> Tarefas.continuar(c.applicationContext, id)
            "tudo" -> Tarefas.pararTudo(c.applicationContext)
            else -> Tarefas.parar(c.applicationContext, id)
        }
    }
}
