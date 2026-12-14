package br.geracaoai.nuvem.work

import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.BatteryManager
import androidx.core.app.NotificationCompat
import androidx.work.*
import br.geracaoai.nuvem.R
import br.geracaoai.nuvem.data.*
import br.geracaoai.nuvem.rosto.RostoCache
import br.geracaoai.nuvem.rosto.RostoDetectado
import br.geracaoai.nuvem.rosto.RostoFontes
import br.geracaoai.nuvem.rosto.RostoLogica
import br.geracaoai.nuvem.rosto.RostoMotor
import br.geracaoai.nuvem.tg.Td
import br.geracaoai.nuvem.tg.TgTopicos
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.drinkless.tdlib.TdApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * "Buscar por rosto": a pessoa dá 1–2 fotos/vídeos dela, escolhe o rosto, escolhe UM grupo/tópico do Telegram e
 * a busca roda só ali, sob demanda: primeiro pelas miniaturas do Telegram (leve), e — se ligada a "Busca mais funda" —
 * depois com uma foto maior / poucos quadros de vídeo só para os que ficaram em dúvida.
 * Tudo no celular. Só lê o Telegram: nada é enviado, encaminhado nem apagado. Não indexa nada por conta própria.
 */
object BuscaRosto {
    const val NOME = "buscar_rosto"
    const val CHAVE_TOPICO = "rosto"
    private const val NOTIF = 53
    private const val NOTIF_FIM = 54
    private const val ARQ_PESSOA = "rosto_pessoa.bin"
    private const val ARQ_RESULTADO = "rosto_resultado.json"
    const val MAX_REFS = 2

    // ---------------- referências ----------------
    /** Foto/vídeo de referência: do celular ([uri]) ou da Nuvem ([nuvem]). */
    class Ref(val rotulo: String, val video: Boolean, val uri: Uri? = null, val nuvem: CloudItem? = null)
    /** Uma pessoa achada nas referências: [foto] = recorte do melhor rosto. */
    class Candidato(val grupo: RostoLogica.Grupo, val foto: Bitmap?, val quadros: Int)

    val refs = MutableStateFlow<List<Ref>>(emptyList())
    val analisandoRef = MutableStateFlow(false)
    val refEstado = MutableStateFlow<String?>(null)
    val candidatos = MutableStateFlow<List<Candidato>>(emptyList())
    val escolhido = MutableStateFlow(-1)
    val temPessoa = MutableStateFlow(false)
    private var obsRef: List<RostoLogica.Obs> = emptyList()

    // ---------------- busca ----------------
    class Achado(val ci: CloudItem, val sim: Float, val n: Int) { val nivel get() = RostoLogica.classificar(sim, n) }

    val rodando = MutableStateFlow(false)
    val estado = MutableStateFlow<String?>(null)
    val achados = MutableStateFlow<List<Achado>>(emptyList())
    val onde = MutableStateFlow<String?>(null)

    private val escopo = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var jobRef: Job? = null

    fun adicionarRef(r: Ref) {
        if (refs.value.size >= MAX_REFS) return
        refs.value = refs.value + r
        candidatos.value = emptyList(); escolhido.value = -1; refEstado.value = null
    }

    fun tirarRef(i: Int) {
        refs.value = refs.value.filterIndexed { k, _ -> k != i }
        candidatos.value = emptyList(); escolhido.value = -1; refEstado.value = null
    }

    /** Lê os quadros/fotos de referência e separa as pessoas que aparecem (no app, sem worker: são só 1–2 arquivos). */
    fun analisarReferencias(c: Context) {
        val app = c.applicationContext
        val lista = refs.value
        if (lista.isEmpty() || analisandoRef.value) return
        analisandoRef.value = true
        candidatos.value = emptyList(); escolhido.value = -1
        refEstado.value = "Lendo as referências…"
        jobRef = escopo.launch {
            var motor: RostoMotor? = null
            val obs = ArrayList<RostoLogica.Obs>(); val recortes = ArrayList<Bitmap?>()
            try {
                val mt = RostoMotor(app).also { motor = it }
                fun guardar(bmp: Bitmap) {
                    for (r in mt.analisar(bmp)) { obs += RostoLogica.Obs(r.emb, r.rosto.score, r.nitidez); recortes += recorte(bmp, r) }
                }
                for ((i, ref) in lista.withIndex()) {
                    refEstado.value = "Lendo a referência ${i + 1} de ${lista.size}…"
                    runCatching { lerReferencia(app, ref, ::guardar) { n -> refEstado.value = "Referência ${i + 1}: quadro $n…" } }
                        .onFailure { if (it is CancellationException) throw it; DiagLog.log("ROSTO", "referência falhou", it) }
                }
                obsRef = obs
                val todos = RostoLogica.agrupar(obs).sortedByDescending { it.membros.size } // quem mais aparece primeiro
                val maior = todos.firstOrNull()?.membros?.size ?: 0
                // rostos que aparecem em pouquíssimos quadros são o mesmo rosto mal pego (de lado, borrado): não mostra
                val grupos = todos.filterIndexed { k, g -> k == 0 || g.membros.size >= maxOf(3, maior / 4) }
                candidatos.value = grupos.map { g -> Candidato(g, recortes.getOrNull(g.membros.first()), g.membros.size) }
                refEstado.value = when {
                    grupos.isEmpty() -> "Não achei rosto de frente e nítido nas referências. Tente outra foto ou vídeo em que o rosto apareça bem."
                    grupos.size == 1 -> "Achei 1 pessoa (${grupos[0].membros.size} rostos)."
                    else -> "Achei ${grupos.size} pessoas. Toque em quem você quer procurar."
                }
                if (grupos.isNotEmpty()) escolherPessoa(app, 0) // já escolhe quem mais aparece; dá pra trocar tocando em outro
            } catch (e: CancellationException) { throw e
            } catch (e: Throwable) {
                DiagLog.log("ROSTO", "analisar referências", e)
                refEstado.value = "Não deu para ler as referências: ${e.message ?: "erro"}"
            } finally { runCatching { motor?.close() }; analisandoRef.value = false }
        }
    }

    private suspend fun lerReferencia(c: Context, ref: Ref, guardar: (Bitmap) -> Unit, aviso: (Int) -> Unit) {
        val uri = ref.uri
        if (uri != null) {
            if (ref.video) {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(c, uri)
                    var n = 0
                    RostoFontes.quadros(mmr, RostoLogica.planoReferencia(RostoFontes.duracaoMs(mmr))) { b -> aviso(++n); guardar(b); true }
                } finally { runCatching { mmr.release() } }
            } else RostoFontes.decodificarUri(c, uri)?.let { b -> try { guardar(b) } finally { b.recycle() } }
            return
        }
        val ci = ref.nuvem ?: return
        if (ci.path.isNotBlank() && File(ci.path).let { it.isFile && it.canRead() }) {
            if (ref.video) {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(ci.path)
                    var n = 0
                    RostoFontes.quadros(mmr, RostoLogica.planoReferencia(RostoFontes.duracaoMs(mmr))) { b -> aviso(++n); guardar(b); true }
                } finally { runCatching { mmr.release() } }
            } else RostoFontes.decodificarArquivo(ci.path)?.let { b -> try { guardar(b) } finally { b.recycle() } }
            return
        }
        Td.init(c)
        if (!Td.awaitReady(30_000)) throw IllegalStateException("Telegram não conectou")
        val m = Td.send(TdApi.GetMessage(ci.chatId, ci.msgId), 20_000)
        if (ref.video) {
            var n = 0
            quadrosDoTelegram(m, RostoLogica.REF_MAX_QUADROS / 2, { false }) { b -> aviso(++n); guardar(b); true }
        } else {
            val f = RostoFontes.arquivoFotoMedia(m) ?: Repo.fileOf(m) ?: return
            val b = RostoFontes.baixar(f, Uso.PRIO_VER) ?: return
            try { RostoFontes.decodificarArquivo(b.path)?.let { bmp -> try { guardar(bmp) } finally { bmp.recycle() } } }
            finally { RostoFontes.apagar(b) }
        }
    }

    /**
     * Quadros de um vídeo do Telegram SEM baixar o vídeo inteiro: lê só os pedaços que o leitor pede.
     * [max] > 0 = plano de referência (~1/s até [max]); senão o plano curto da busca funda.
     */
    internal suspend fun quadrosDoTelegram(m: TdApi.Message, max: Int, parar: () -> Boolean, cada: (Bitmap) -> Boolean) {
        val (f0, durConhecida) = RostoFontes.arquivoVideo(m) ?: return
        val f = runCatching { Td.send(TdApi.GetFile(f0.id), 15_000) }.getOrDefault(f0)
        val tam = maxOf(f.size, f.expectedSize)
        if (tam <= 0L) return
        val completo = f.local?.isDownloadingCompleted == true && File(f.local.path).exists()
        val mmr = MediaMetadataRetriever()
        try {
            if (completo) mmr.setDataSource(f.local.path) else mmr.setDataSource(RostoFontes.TdFonte(f.id, tam))
            val dur = durConhecida.takeIf { it > 0 } ?: RostoFontes.duracaoMs(mmr)
            val plano = if (max > 0) RostoLogica.planoReferencia(dur, max = max) else RostoLogica.planoFundo(dur)
            RostoFontes.quadros(mmr, plano, parar, cada)
        } finally {
            runCatching { mmr.release() }
            RostoFontes.apagarPedacos(f.id, completo)
        }
    }

    /** Recorte quadrado em volta do rosto (×1,7), 112 px (como o Player). */
    private fun recorte(bmp: Bitmap, d: RostoDetectado): Bitmap? = runCatching {
        val r = d.rosto
        val cx = (r.x0 + r.x1) / 2f; val cy = (r.y0 + r.y1) / 2f
        val lado = (maxOf(r.x1 - r.x0, r.y1 - r.y0) * 1.7f).coerceAtMost(minOf(bmp.width, bmp.height).toFloat()).coerceAtLeast(8f)
        val x = (cx - lado / 2).coerceIn(0f, bmp.width - lado).toInt(); val y = (cy - lado / 2).coerceIn(0f, bmp.height - lado).toInt()
        val rec = Bitmap.createBitmap(bmp, x, y, lado.toInt().coerceAtMost(bmp.width - x), lado.toInt().coerceAtMost(bmp.height - y))
        Bitmap.createScaledBitmap(rec, 112, 112, true).also { if (rec !== bmp && it !== rec) rec.recycle() }
    }.getOrNull()

    /** A pessoa escolhida vira a média dos melhores rostos dela (guardada só no celular). */
    /** Um resultado por vídeo/foto: cópias do mesmo arquivo (mesmo id do Telegram, ou mesmo tamanho e nome) aparecem uma vez só, a de maior nota. */
    fun umPorVideo(l: List<Achado>): List<Achado> {
        val vistos = HashSet<String>()
        return l.sortedByDescending { it.sim }.filter { a ->
            val ci = a.ci
            val k1 = ci.uniqueId.takeIf { it.isNotBlank() }?.let { "u:$it" }
            val k2 = if (ci.size > 0) "s:${ci.size}:${ci.isVideo}" else null
            val ks = listOfNotNull(k1, k2, "m:${ci.chatId}:${ci.msgId}")
            if (ks.any { it in vistos }) false else { vistos.addAll(ks); true }
        }
    }

    fun escolherPessoa(c: Context, i: Int) {
        val g = candidatos.value.getOrNull(i)?.grupo ?: return
        val p = RostoLogica.pessoa(obsRef, g) ?: return
        runCatching { File(c.filesDir, ARQ_PESSOA).writeBytes(RostoLogica.codificar(listOf(RostoLogica.Face(p, g.membros.size)))) }
        escolhido.value = i
        temPessoa.value = true
    }

    fun lerPessoa(c: Context): FloatArray? =
        runCatching { RostoLogica.decodificar(File(c.filesDir, ARQ_PESSOA).readBytes())?.firstOrNull()?.emb }.getOrNull()

    /** Ao abrir a tela: a pessoa e o último resultado guardados. */
    suspend fun carregar(c: Context) {
        if (!temPessoa.value) temPessoa.value = File(c.filesDir, ARQ_PESSOA).length() > 0
        if (achados.value.isNotEmpty() || rodando.value) return
        val o = runCatching { JSONObject(File(c.filesDir, ARQ_RESULTADO).readText()) }.getOrNull() ?: return
        onde.value = o.optString("onde").ifBlank { null }
        val a = o.optJSONArray("r") ?: return
        if (!Td.ready) return
        val out = ArrayList<Achado>()
        for (k in 0 until minOf(a.length(), 400)) {
            val x = a.getJSONArray(k)
            val m = runCatching { Td.send(TdApi.GetMessage(x.getLong(0), x.getLong(1)), 10_000) }.getOrNull() ?: continue
            val ci = Repo.toCloud(m) ?: continue
            out += Achado(ci.copy(mini = null), x.getDouble(2).toFloat(), x.getInt(3))
        }
        if (achados.value.isEmpty() && !rodando.value) achados.value = umPorVideo(out)
    }

    internal fun salvarResultado(c: Context, l: List<Achado>, ondeTxt: String) {
        val a = JSONArray(); l.take(400).forEach { a.put(JSONArray().put(it.ci.chatId).put(it.ci.msgId).put(it.sim.toDouble()).put(it.n)) }
        runCatching { File(c.filesDir, ARQ_RESULTADO).writeText(JSONObject().put("onde", ondeTxt).put("r", a).toString()) }
    }

    fun iniciar(c: Context, e: EscolhaTopico, funda: Boolean) {
        rodando.value = true
        achados.value = emptyList()
        onde.value = e.rotulo
        estado.value = "Começando…"
        val dados = Data.Builder().putLong("chat", e.chatId).putInt("topico", e.topicoId)
            .putString("chatTitulo", e.chatTitulo).putString("topicoNome", e.topicoNome).putBoolean("funda", funda)
            .putLongArray("tams", tamanhosRefs(c)).build()
        WorkManager.getInstance(c).enqueueUniqueWork(NOME, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<BuscaRostoWorker>().setInputData(dados).build())
    }

    /** Tamanho exato (bytes) dos arquivos de referência: o mesmo arquivo no grupo é achado na hora, com certeza. */
    private fun tamanhosRefs(c: Context): LongArray = refs.value.mapNotNull { r ->
        r.nuvem?.size?.takeIf { it > 0 } ?: r.uri?.let { u ->
            runCatching {
                c.contentResolver.query(u, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { cur ->
                    if (cur.moveToFirst() && !cur.isNull(0)) cur.getLong(0) else null
                }
            }.getOrNull() ?: runCatching { c.contentResolver.openAssetFileDescriptor(u, "r")?.use { it.length } }.getOrNull()
        }?.takeIf { it > 0 }
    }.toLongArray()

    fun cancelar(c: Context) {
        WorkManager.getInstance(c).cancelUniqueWork(NOME)
        rodando.value = false
        estado.value = "Busca parada." + if (achados.value.isNotEmpty()) " O que já achei continua aqui." else ""
    }

    /** "Esquecer" = apaga a pessoa e os rostos já lidos (do celular). */
    fun esquecer(c: Context) {
        runCatching { File(c.filesDir, ARQ_PESSOA).delete() }
        runCatching { File(c.filesDir, ARQ_RESULTADO).delete() }
        RostoCache.limpar(c)
        temPessoa.value = false; escolhido.value = -1; candidatos.value = emptyList(); obsRef = emptyList()
        achados.value = emptyList(); refs.value = emptyList(); refEstado.value = null; estado.value = null
    }

    internal fun notificarFim(c: Context, texto: String) {
        val n = NotificationCompat.Builder(c, Backup.CHANNEL).setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Buscar por rosto").setContentText(texto)
            .setStyle(NotificationCompat.BigTextStyle().bigText(texto)).setAutoCancel(true).build()
        runCatching { c.getSystemService(NotificationManager::class.java)?.notify(NOTIF_FIM, n) }
    }

    internal fun notifId() = NOTIF
}

class BuscaRostoWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    private fun info(t: String, f: Int, tot: Int) = ForegroundInfo(BuscaRosto.notifId(), NotificationCompat.Builder(applicationContext, Backup.CHANNEL)
        .setSmallIcon(R.drawable.ic_stat).setContentTitle("Buscando por rosto").setContentText(t)
        .addAction(0, "Parar", Tarefas.acao(applicationContext, BuscaRosto.NOME))
        .setOngoing(true).setOnlyAlertOnce(true).setSilent(true).setProgress(tot.coerceAtLeast(1), f, tot == 0).build(),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    override suspend fun getForegroundInfo() = info("Preparando…", 0, 0)

    private var ultimo = 0L
    private fun aviso(t: String, f: Int = 0, tot: Int = 0) {
        BuscaRosto.estado.value = t
        val agora = System.currentTimeMillis()
        if (agora - ultimo > 800) { ultimo = agora; runCatching { setForegroundAsync(info(t, f, tot)) } }
    }

    /** Bateria baixa (≤ 15%) e fora da tomada: para, pra não acabar com o celular. */
    private fun bateriaBaixa(): Boolean = runCatching {
        val bm = applicationContext.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) in 0..15 && !bm.isCharging
    }.getOrDefault(false)

    @Volatile private var alvo: FloatArray? = null
    private val lista = ArrayList<Achado>()
    private val trava = Any()
    private fun publicar(a: Achado) {
        synchronized(trava) {
            val i = lista.indexOfFirst { it.ci.chatId == a.ci.chatId && it.ci.msgId == a.ci.msgId }
            if (i >= 0) { if (lista[i].sim >= a.sim) return; lista[i] = a } else lista += a
            BuscaRosto.achados.value = BuscaRosto.umPorVideo(lista)
        }
    }
    private fun contagem(): Pair<Int, Int> = synchronized(trava) { lista.count { it.nivel == RostoLogica.Nivel.FORTE } to lista.count { it.nivel == RostoLogica.Nivel.PARECIDO } }

    /** Passo leve: só a miniatura do Telegram (vídeo: a capa; foto: ~320 px). Nada de baixar vídeo. */
    private suspend fun rostosMiniatura(motor: RostoMotor, ci: CloudItem): List<RostoLogica.Face>? {
        RostoCache.ler(applicationContext, ci.chatId, ci.msgId, RostoCache.MINIATURA)?.let { return it }
        val noApp = Repo.thumbDisk(ci).takeIf { it.length() > 0 }
        var baixado: RostoFontes.Baixado? = null
        val path = noApp?.path ?: run {
            val m = runCatching { Td.send(TdApi.GetMessage(ci.chatId, ci.msgId), 20_000) }.getOrNull() ?: return null
            val f = RostoFontes.arquivoMiniatura(m) ?: run {
                // sem miniatura no Telegram: fica para a busca funda
                RostoCache.gravar(applicationContext, ci.chatId, ci.msgId, RostoCache.MINIATURA, emptyList()); return emptyList()
            }
            baixado = runCatching { RostoFontes.baixar(f) }.getOrNull() ?: return null
            baixado!!.path
        }
        try {
            val bmp = RostoFontes.decodificarArquivo(path, RostoFontes.QUADRO) ?: return emptyList()
            val faces = try { motor.analisar(bmp, RostoLogica.LARGURA_MIN_MINI, RostoLogica.NITIDEZ_MIN_MINI).map { RostoLogica.Face(it.emb, 1) } }
                finally { bmp.recycle() }
            RostoCache.gravar(applicationContext, ci.chatId, ci.msgId, RostoCache.MINIATURA, faces)
            return faces
        } finally { RostoFontes.apagar(baixado) }
    }

    /** Passo fundo (opcional): foto num tamanho médio, ou 4 quadros do vídeo lidos em pedaços. */
    private suspend fun rostosFundo(motor: RostoMotor, ci: CloudItem): List<RostoLogica.Face>? {
        RostoCache.ler(applicationContext, ci.chatId, ci.msgId, RostoCache.FUNDA)?.let { return it }
        val m = runCatching { Td.send(TdApi.GetMessage(ci.chatId, ci.msgId), 20_000) }.getOrNull() ?: return null
        val faces: List<RostoLogica.Face> = if (RostoFontes.ehVideo(m)) {
            val embs = ArrayList<FloatArray>()
            // olha o vídeo inteiro (1 quadro a cada 2 s) e para assim que achar a pessoa com certeza
            val alvoAgora = alvo
            BuscaRosto.quadrosDoTelegram(m, 0, { isStopped }) { b ->
                val novos = motor.analisar(b).map { it.emb }
                embs += novos
                val achou = alvoAgora != null && novos.isNotEmpty() &&
                    RostoLogica.melhor(alvoAgora, novos.map { RostoLogica.Face(it, 1) })?.let { it.first >= RostoLogica.FORTE_UNICO } == true
                !isStopped && !achou
            }
            if (isStopped) return null
            RostoLogica.trilhas(embs)
        } else {
            val f = RostoFontes.arquivoFotoMedia(m) ?: return emptyList()
            val b = RostoFontes.baixar(f) ?: return null
            try {
                val bmp = RostoFontes.decodificarArquivo(b.path) ?: return emptyList()
                try { motor.analisar(bmp).map { RostoLogica.Face(it.emb, 1) } } finally { bmp.recycle() }
            } finally { RostoFontes.apagar(b) }
        }
        RostoCache.gravar(applicationContext, ci.chatId, ci.msgId, RostoCache.FUNDA, faces)
        return faces
    }

    override suspend fun doWork(): Result {
        runCatching { setForeground(info("Preparando…", 0, 0)) }
        val keep = KeepAlive(applicationContext).also { it.acquire() }
        var motor: RostoMotor? = null
        val e = EscolhaTopico(inputData.getLong("chat", 0L), inputData.getString("chatTitulo") ?: "",
            inputData.getInt("topico", 0), inputData.getString("topicoNome") ?: "")
        val funda = inputData.getBoolean("funda", false)
        val feitos = AtomicInteger(0)
        var total = 0
        fun resumo(): String { val (f, pa) = contagem(); return "$f com certeza" + if (pa > 0) ", $pa parecidos" else "" }
        try {
            if (e.chatId == 0L) { BuscaRosto.estado.value = "Escolha o grupo e o tópico."; return Result.success() }
            val pessoa = BuscaRosto.lerPessoa(applicationContext)
            alvo = pessoa
            if (pessoa == null) { BuscaRosto.estado.value = "Escolha primeiro o rosto da pessoa."; return Result.success() }
            if (bateriaBaixa()) { BuscaRosto.estado.value = "Bateria baixa: ponha para carregar e tente de novo."; return Result.success() }
            Td.init(applicationContext)
            if (!Td.awaitReady(60_000)) { BuscaRosto.estado.value = "Sem conexão com o Telegram. Tente de novo."; return Result.success() }

            // 1) lista as fotos e vídeos do tópico, direto do Telegram
            val itens = ArrayList<CloudItem>()
            TgTopicos.cadaMidia(e, parar = { isStopped }, aviso = { n -> aviso("Lendo ${e.rotulo}: ${RostoLogica.milhar(n)} fotos e vídeos…") }) { m ->
                Repo.toCloud(m)?.let { itens += it.copy(mini = null) }
            }
            if (isStopped) return Result.success()
            total = itens.size
            if (total == 0) { BuscaRosto.estado.value = "Nenhuma foto ou vídeo em ${e.rotulo}."; return Result.success() }
            aviso("Achei ${RostoLogica.milhar(total)} fotos e vídeos. Procurando o rosto…", 0, total)

            val mt = RostoMotor(applicationContext).also { motor = it }
            // o mesmo arquivo das referências (mesmo tamanho exato) = achado com certeza, sem precisar olhar o rosto
            val tams = (inputData.getLongArray("tams") ?: LongArray(0)).toHashSet()
            if (tams.isNotEmpty()) itens.filter { it.size in tams }.forEach { publicar(Achado(it, 1f, 99)) }
            val duvida = java.util.Collections.synchronizedList(ArrayList<CloudItem>())
            var parouBateria = false

            suspend fun passo(lista: List<CloudItem>, paralelo: Int, fase: String, analisar: suspend (CloudItem) -> List<RostoLogica.Face>?, depois: (CloudItem, Pair<Float, Int>?) -> Unit) {
                feitos.set(0)
                val vagas = Semaphore(paralelo)
                coroutineScope {
                    for (ci in lista) {
                        vagas.acquire()
                        if (Uso.vendo) {
                            aviso("Pausado enquanto você vê a foto/vídeo", feitos.get(), lista.size)
                            Uso.esperarLivre(600_000) { isStopped }
                        }
                        if (feitos.get() % 50 == 0 && bateriaBaixa()) parouBateria = true
                        if (isStopped || parouBateria) { vagas.release(); break }
                        launch(Dispatchers.IO) {
                            try {
                                val faces = try { analisar(ci) } catch (x: CancellationException) { throw x } catch (x: Exception) { null }
                                val m = faces?.let { RostoLogica.melhor(pessoa, it) }
                                if (m != null && RostoLogica.classificar(m.first, m.second) != RostoLogica.Nivel.NADA) publicar(Achado(ci, m.first, m.second))
                                depois(ci, m)
                                val f = feitos.incrementAndGet()
                                aviso("$fase${RostoLogica.progresso(f, lista.size)} • ${resumo()}", f, lista.size)
                            } finally { vagas.release() }
                        }
                    }
                }
            }

            // 2) passo leve: miniaturas
            // vídeo: a capa quase nunca mostra o rosto direito, então todo vídeo que não deu "com certeza" vai pros quadros
            passo(itens, 3, "", { rostosMiniatura(mt, it) }) { ci, m ->
                val forte = m != null && RostoLogica.classificar(m.first, m.second) == RostoLogica.Nivel.FORTE
                if (funda && !forte && (ci.isVideo || RostoLogica.precisaFundo(m))) duvida += ci
            }

            // 3) busca mais funda (só se ligada), só para quem ficou em dúvida
            if (funda && !isStopped && !parouBateria && duvida.isNotEmpty()) {
                val emDuvida = ArrayList(duvida)
                aviso("Olhando dentro de ${RostoLogica.milhar(emDuvida.size)} vídeos e fotos…", 0, emDuvida.size)
                passo(emDuvida, 2, "Busca funda: ", { rostosFundo(mt, it) }) { _, _ -> }
            }

            val fim = when {
                isStopped -> return Result.success()
                parouBateria -> "Parei por bateria baixa: ${resumo()}. Ponha para carregar e procure de novo (o que já foi visto não é lido de novo)."
                else -> "Pronto: ${resumo()} em ${RostoLogica.milhar(total)} fotos e vídeos de ${e.rotulo}."
            }
            BuscaRosto.estado.value = fim
            BuscaRosto.notificarFim(applicationContext, fim)
            return Result.success()
        } catch (x: CancellationException) {
            BuscaRosto.estado.value = "Busca parada: ${resumo()}."
            throw x
        } catch (x: Exception) {
            DiagLog.log("ROSTO", "busca falhou", x)
            BuscaRosto.estado.value = "Não deu: ${x.message ?: "erro"}. Toque de novo (o que já foi visto não é lido de novo)."
            return Result.success()
        } finally {
            runCatching { motor?.close() }
            keep.release()
            BuscaRosto.salvarResultado(applicationContext, synchronized(trava) { lista.sortedByDescending { it.sim } }, e.rotulo)
            BuscaRosto.rodando.value = false
        }
    }
}

private typealias Achado = BuscaRosto.Achado
