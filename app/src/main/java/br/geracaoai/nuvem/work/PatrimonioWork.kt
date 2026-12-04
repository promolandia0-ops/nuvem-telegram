package br.geracaoai.nuvem.work

import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.*
import br.geracaoai.nuvem.R
import br.geracaoai.nuvem.data.*
import br.geracaoai.nuvem.tg.Td
import br.geracaoai.nuvem.tg.TdException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import org.drinkless.tdlib.TdApi

/** Analisar tudo (celular × grupo) e apagar as repetidas do grupo, em segundo plano (não para se sair do app). */
object PatrimonioTrab {
    const val NOME = "patrimonio"
    const val ANALISAR = 0
    const val APAGAR_REPETIDAS = 1
    const val RELATORIO = 2
    /** Resumo por pasta do último relatório e onde o arquivo foi salvo. */
    val resumo = MutableStateFlow<List<Relatorio.Linha>>(emptyList())
    val arquivoRelatorio = MutableStateFlow<String?>(null)
    val estado = MutableStateFlow<String?>(null)
    val rodando = MutableStateFlow(false)
    /** Última análise (a tela mostra). */
    val resultado = MutableStateFlow<Patrimonio.Resultado?>(null)

    fun iniciar(c: Context, modo: Int) {
        rodando.value = true
        estado.value = if (modo == ANALISAR) "Começando a análise…" else "Conferindo as repetidas…"
        WorkManager.getInstance(c).enqueueUniqueWork(NOME, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<PatrimonioWorker>().setInputData(workDataOf("modo" to modo))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
    }
    fun cancelar(c: Context) { WorkManager.getInstance(c).cancelUniqueWork(NOME); rodando.value = false; estado.value = "Parado." }
}

class PatrimonioWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    private fun info(t: String) = ForegroundInfo(46, NotificationCompat.Builder(applicationContext, Backup.CHANNEL)
        .setSmallIcon(R.drawable.ic_stat).setContentTitle("Analisando a nuvem").setContentText(t).addAction(0, "Parar", Tarefas.acao(applicationContext, "patrimonio"))
        .setOngoing(true).setOnlyAlertOnce(true).setSilent(true).setProgress(1, 0, true).build(),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    override suspend fun getForegroundInfo() = info("Preparando…")

    private var ultimo = 0L
    private fun aviso(t: String) {
        PatrimonioTrab.estado.value = t
        val agora = System.currentTimeMillis()
        if (agora - ultimo > 800) { ultimo = agora; runCatching { setForegroundAsync(info(t)) } }
    }

    override suspend fun doWork(): Result {
        runCatching { setForeground(info("Preparando…")) }
        val keep = KeepAlive(applicationContext).also { it.acquire() }
        val modo = inputData.getInt("modo", PatrimonioTrab.ANALISAR)
        try {
            Td.init(applicationContext)
            if (!Td.awaitReady(60_000)) { PatrimonioTrab.estado.value = "Telegram não conectou. Tente de novo."; return Result.success() }
            var res = Patrimonio.ultimo?.takeIf { modo == PatrimonioTrab.APAGAR_REPETIDAS && System.currentTimeMillis() - it.quando < 20 * 60_000L }
                ?: Patrimonio.analisar(applicationContext) { aviso(it) }
            PatrimonioTrab.resultado.value = res
            if (modo == PatrimonioTrab.APAGAR_REPETIDAS) {
                // DESLIGADO: não apaga nada do grupo
                PatrimonioTrab.estado.value = "Apagar repetidas está desligado. Nada foi apagado."
                return Result.success()
            }
            if (false) {
                val apagar = res.repetidasGrupo.flatMap { it.drop(1) }
                if (apagar.isEmpty()) { PatrimonioTrab.estado.value = "Nenhuma foto repetida no grupo ✓"; return Result.success() }
                // a que fica herda os dados da apagada (hash do arquivo do celular, pasta): o backup não sobe de novo
                Db.transaction {
                    for (g in res.repetidasGrupo) {
                        val fica = g.first()
                        val ci = Db.getCloud(fica.chat, fica.msg)
                        if (ci != null && ci.hash.isNotBlank()) continue
                        val doador = g.drop(1).firstNotNullOfOrNull { p -> Db.getCloud(p.chat, p.msg)?.takeIf { it.hash.isNotBlank() } } ?: continue
                        Db.putCloud((ci ?: doador.copy(msgId = fica.msg, chatId = fica.chat, uniqueId = fica.uniq)).copy(hash = doador.hash,
                            folder = ci?.folder?.takeIf { it.isNotBlank() } ?: doador.folder, path = ci?.path?.takeIf { it.isNotBlank() } ?: doador.path))
                    }
                }
                var feitos = 0
                for ((chat, doChat) in apagar.groupBy { it.chat }) for (lote in doChat.chunked(100)) {
                    if (isStopped) break
                    aviso("Apagando repetidas: ${feitos + 1}–${feitos + lote.size} de ${apagar.size}")
                    var t = 0
                    while (true) {
                        try { Td.send(TdApi.DeleteMessages(chat, lote.map { it.msg }.toLongArray(), true), 30_000); break }
                        catch (e: TdException) { val s = Patrimonio.esperaFlood(e); if (s != null && t++ < 5) { delay((s + 1) * 1000L); continue }; throw e }
                    }
                    Db.transaction { lote.forEach { Db.deleteCloud(it.chat, it.msg) } }
                    feitos += lote.size
                }
                runCatching { Repo.pushIndex(res.dest) }
                // tira do resultado o que foi apagado
                val apagadas = apagar.map { it.chat to it.msg }.toHashSet()
                res = Patrimonio.Resultado(System.currentTimeMillis(), res.celular, res.nuvem.filter { (it.chat to it.msg) !in apagadas }, res.topicos, res.dest,
                    res.pasta, res.faltando, res.jaNaNuvem, emptyList(), res.repetidasCelular, res.foraDoLugar, res.recuperadas, res.soltas, res.relocalizadas, res.sumiram, res.foraDoGrupo)
                Patrimonio.ultimo = res; PatrimonioTrab.resultado.value = res
                PatrimonioTrab.estado.value = "Pronto: $feitos fotos/vídeos repetidos apagados do grupo. Ficou a de melhor qualidade de cada."
            } else if (modo == PatrimonioTrab.RELATORIO) {
                aviso("Montando o relatório (só leitura)…")
                val (arq, linhas) = Relatorio.gerar(applicationContext, res) { aviso(it) }
                PatrimonioTrab.resumo.value = linhas; PatrimonioTrab.arquivoRelatorio.value = arq
                PatrimonioTrab.estado.value = "Relatório pronto: ${res.nuvem.size} fotos e vídeos lidos" + (arq?.let { " • salvo em $it" } ?: "") + ". Nada foi mexido."
            } else {
                PatrimonioTrab.estado.value = "Análise pronta ✓" +
                    (if (res.relocalizadas > 0) " ${res.relocalizadas} itens achados em outro lugar e corrigidos." else "") +
                    (if (res.sumiram > 0) " ${res.sumiram} não existem mais no Telegram (o backup manda de novo do celular)." else "")
                Repo.sumidos.value = 0
            }
            return Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) {
            PatrimonioTrab.estado.value = "Não deu: ${e.message ?: "erro"}. Toque de novo."
            return Result.success()
        } finally { keep.release(); PatrimonioTrab.rodando.value = false }
    }
}
