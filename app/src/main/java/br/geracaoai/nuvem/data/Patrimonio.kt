package br.geracaoai.nuvem.data

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.util.Size
import br.geracaoai.nuvem.tg.Td
import br.geracaoai.nuvem.tg.TdException
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.drinkless.tdlib.TdApi
import java.io.File

/** Uma mensagem com mídia no Telegram (grupo, Mensagens Salvas, canal antigo). */
data class Peca(
    val chat: Long, val msg: Long, val tipo: Int, val w: Int, val h: Int, val bytes: Long, val dur: Int,
    val album: Long, val topico: Int, val data: Int, val legenda: String, val grossa: ByteArray?, val uniq: String,
    val nome: String, val mime: String,
) {
    val ehImagem get() = tipo == FOTO || tipo == DOC_IMAGEM
    val pixels get() = w.toLong() * h
    companion object { const val FOTO = 0; const val VIDEO = 1; const val DOC_IMAGEM = 2; const val DOC_VIDEO = 3; const val DOC = 4 }
}

/** Uma foto/vídeo do celular (todas as pastas, igual ao "Recentes" da Galeria). */
data class FotoCel(
    val id: Long, val uri: Uri, val path: String, val nome: String, val pasta: String, val size: Long, val mtime: Long,
    val taken: Long, var w: Int, var h: Int, val dur: Long, val video: Boolean, val mime: String,
    var grossa: ByteArray? = null, var fina: ByteArray? = null,
) { val pixels get() = w.toLong() * h }

/**
 * Lê tudo o que está no Telegram e no celular e compara pelo CONTEÚDO (não só pelo nome):
 * o que já foi, o que falta, de qual pasta veio cada coisa no grupo e o que está repetido.
 */
object Patrimonio {
    /** Tópicos que não são pasta do celular. */
    val TOPICOS_DE_TIPO = setOf("fotos", "vídeos", "videos", "arquivos", "outros", "general", "geral")
    const val PUTARIA = "Putaria"
    /** Não deu para saber de que pasta veio: não é copiado para lugar nenhum, só aparece no relatório. */
    const val SEM_PASTA = "Sem pasta (conferir)"

    // ---------------- Telegram ----------------
    fun peca(m: TdApi.Message, topicos: Map<Int, String>): Peca? {
        val topico = (m.topicId as? TdApi.MessageTopicForum)?.forumTopicId ?: 0
        val leg = Repo.captionOf(m) ?: ""
        return when (val c = m.content) {
            is TdApi.MessagePhoto -> {
                val g = Repo.largestPhoto(c.photo) ?: return null
                Peca(m.chatId, m.id, Peca.FOTO, g.width, g.height, g.photo.size.toLong().takeIf { it > 0 } ?: g.photo.expectedSize, 0,
                    m.mediaAlbumId, topico, m.date, leg, Phash.deBytes(c.photo.minithumbnail?.data, Phash.GROSSO), g.photo.remote?.uniqueId ?: "", "", "image/jpeg")
            }
            is TdApi.MessageVideo -> Peca(m.chatId, m.id, Peca.VIDEO, c.video.width, c.video.height, c.video.video.size.toLong().takeIf { it > 0 } ?: c.video.video.expectedSize,
                c.video.duration, m.mediaAlbumId, topico, m.date, leg, Phash.deBytes(c.video.minithumbnail?.data, Phash.GROSSO),
                c.video.video.remote?.uniqueId ?: "", c.video.fileName ?: "", c.video.mimeType ?: "video/mp4")
            is TdApi.MessageDocument -> {
                val d = c.document
                if (Repo.isIndexMessage(m)) return null
                val mime = (d.mimeType ?: "").ifBlank { Meta.mimeFromName(d.fileName ?: "") }.let { if (it.startsWith("image/") || it.startsWith("video/")) it else Meta.mimeFromName(d.fileName ?: "").ifBlank { it } }
                val tipo = when { mime.startsWith("image/") && !mime.contains("gif") && !mime.contains("svg") -> Peca.DOC_IMAGEM; mime.startsWith("video/") -> Peca.DOC_VIDEO; else -> Peca.DOC }
                Peca(m.chatId, m.id, tipo, d.thumbnail?.width ?: 0, d.thumbnail?.height ?: 0, d.document.size.toLong().takeIf { it > 0 } ?: d.document.expectedSize, 0,
                    m.mediaAlbumId, topico, m.date, leg, Phash.deBytes(d.minithumbnail?.data, Phash.GROSSO), d.document.remote?.uniqueId ?: "", d.fileName ?: "", mime)
            }
            else -> null
        }
    }

    /** Todas as mensagens com mídia dos chats. Os tópicos do grupo são lidos ao mesmo tempo (4 de cada vez), não um por um. */
    suspend fun lerNuvem(chats: List<Long>, aviso: (String) -> Unit, completos: MutableSet<Long>? = null): Pair<List<Peca>, Map<Long, Map<Int, String>>> = withContext(Dispatchers.IO) {
        val out = java.util.Collections.synchronizedList(ArrayList<Peca>()); val nomes = HashMap<Long, Map<Int, String>>()
        val vagas = Semaphore(4)
        for (chat in chats.distinct().filter { it != 0L }) {
            var inteiro = runCatching { Td.send(TdApi.GetChat(chat), 20_000) }.isSuccess
            val tops = runCatching { Topics.list(chat) }.getOrDefault(emptyList())
            val mapa = tops.associate { it.forumTopicId to it.name }
            nomes[chat] = mapa
            val ids = if (tops.isEmpty()) listOf(0) else tops.map { it.forumTopicId }
            val vistos = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
            coroutineScope {
                for (t in ids) launch {
                    vagas.withPermit {
                        var from = 0L; var vazias = 0; var paginas = 0
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val r = try {
                                if (t != 0) Td.send(TdApi.GetForumTopicHistory(chat, t, from, 0, 100), 30_000)
                                else Td.send(TdApi.GetChatHistory().apply { chatId = chat; fromMessageId = from; offset = 0; limit = 100; onlyLocal = false }, 30_000)
                            } catch (e: TdException) {
                                val s = esperaFlood(e)
                                if (s != null) { delay((s + 1) * 1000L); continue }
                                inteiro = false
                                break
                            }
                            val msgs = r.messages ?: emptyArray()
                            for (m in msgs) if (vistos.add(m.id)) peca(m, mapa)?.let { out += it }
                            paginas++
                            aviso("Lendo o Telegram: ${out.size} fotos e vídeos")
                            if (msgs.isEmpty()) { if (++vazias >= 2) break } else { vazias = 0; from = msgs.last().id }
                            if (paginas > 2000) { inteiro = false; break }
                        }
                    }
                }
            }
            if (inteiro) completos?.add(chat)
        }
        ArrayList(out) to nomes
    }

    fun esperaFlood(e: TdException): Long? {
        val m = e.message ?: ""
        Regex("""retry after (\d+)""", RegexOption.IGNORE_CASE).find(m)?.groupValues?.get(1)?.toLongOrNull()?.let { return it }
        floodWaitSeconds(m)?.let { return it.toLong() }
        return if (e.code == 429) 10 else null
    }

    /** Assinatura fina (miniatura de 320 px) de uma mensagem do Telegram; baixa ~20 KB e guarda. */
    suspend fun finaNuvem(p: Peca): ByteArray? {
        if (p.uniq.isNotBlank()) Db.phNuvem(p.uniq)?.let { return it }
        val m = runCatching { Td.send(TdApi.GetMessage(p.chat, p.msg), 20_000) }.getOrNull() ?: return null
        val f = Repo.thumbFileOf(m) ?: return null
        val local = runCatching { Td.send(TdApi.DownloadFile(f.id, 1, 0, 0, true), 60_000) }.getOrNull() ?: return null
        val path = local.local?.path?.takeIf { local.local.isDownloadingCompleted && it.isNotBlank() } ?: return null
        val fina = Phash.deArquivo(path)?.second ?: return null
        if (p.uniq.isNotBlank()) Db.putPhNuvem(p.uniq, fina)
        return fina
    }

    // ---------------- Celular ----------------
    /** Todas as fotos e vídeos do celular, com a assinatura visual (calculada uma vez e guardada). */
    suspend fun lerCelular(c: Context, aviso: (String) -> Unit): List<FotoCel> = withContext(Dispatchers.IO) {
        val coll = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val proj = arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.DATA, MediaStore.Files.FileColumns.DISPLAY_NAME, MediaStore.Files.FileColumns.SIZE, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.Files.FileColumns.DATE_MODIFIED, MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME,
            MediaStore.Files.FileColumns.MIME_TYPE, MediaStore.Files.FileColumns.MEDIA_TYPE, MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT, MediaStore.MediaColumns.DURATION, MediaStore.MediaColumns.ORIENTATION)
        val sel = "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE},${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO})"
        val lista = ArrayList<FotoCel>()
        c.contentResolver.query(coll, proj, sel, null, "${MediaStore.MediaColumns.DATE_TAKEN} DESC")?.use { k ->
            while (k.moveToNext()) {
                val video = k.getInt(8) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                val id = k.getLong(0)
                val base = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL) else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                var w = k.getInt(9); var h = k.getInt(10)
                if (k.getInt(12) % 180 == 90) { val t = w; w = h; h = t }
                lista += FotoCel(id, ContentUris.withAppendedId(base, id), k.getString(1) ?: "", k.getString(2) ?: "", k.getString(6) ?: "",
                    k.getLong(3), k.getLong(5) * 1000, k.getLong(4).takeIf { it > 0 } ?: k.getLong(5) * 1000, w, h,
                    k.getLong(11), video, k.getString(7) ?: "")
            }
        }
        var feitos = 0
        val sem = Semaphore(4)
        coroutineScope {
            lista.chunked(200).forEach { lote ->
                lote.map { f ->
                    async {
                        sem.withPermit {
                            val ph = Db.phLocal(f.path, f.size, f.mtime) ?: runCatching {
                                val bmp = c.contentResolver.loadThumbnail(f.uri, Size(128, 128), null)
                                try { Db.PhLocal(bmp.width, bmp.height, Phash.deBitmap(bmp, Phash.GROSSO), Phash.deBitmap(bmp, Phash.FINO)) } finally { bmp.recycle() }
                            }.getOrNull()?.also { Db.putPhLocal(f.path, f.size, f.mtime, it) }
                            if (ph != null) {
                                f.grossa = ph.grossa; f.fina = ph.fina
                                if (f.w <= 0 || f.h <= 0) { f.w = ph.w; f.h = ph.h }   // sem medida na galeria: usa o formato da miniatura
                            }
                        }
                    }
                }.awaitAll()
                feitos += lote.size
                aviso("Olhando as fotos do celular: $feitos de ${lista.size}")
            }
        }
        lista
    }

    // ---------------- Comparação ----------------
    /** Índice de candidatos pela assinatura grossa (4 faixas). */
    class Indice<T>(itens: List<T>, grossa: (T) -> ByteArray?) {
        private val mapa = HashMap<Int, MutableList<T>>()
        init { for (i in itens) grossa(i)?.let { g -> for (k in Phash.faixas(g)) mapa.getOrPut(k) { ArrayList() }.add(i) } }
        fun candidatos(g: ByteArray?): Set<T> {
            if (g == null) return emptySet()
            val out = LinkedHashSet<T>()
            // faixa muito comum (fotos escuras/lisas) não ajuda a achar e deixaria tudo lento
            for (k in Phash.faixas(g)) mapa[k]?.let { if (it.size <= 400) out.addAll(it) }
            return out
        }
    }

    fun slugDaLegenda(leg: String): String? =
        Regex("""#([a-z0-9_]+)""").findAll(leg.lowercase()).map { it.groupValues[1] }.firstOrNull { !Regex("""\d{4}_\d{2}""").matches(it) && it != "nuvem" }

    /** A ficha que o backup escreve na legenda: "#nuvem v1 {h, s, t, n, m, f (pasta), p (caminho), k}". */
    fun metaNuvem(leg: String): org.json.JSONObject? {
        val i = leg.indexOf("#nuvem"); if (i < 0) return null
        val a = leg.indexOf('{', i); val b = leg.lastIndexOf('}')
        if (a < 0 || b <= a) return null
        return runCatching { org.json.JSONObject(leg.substring(a, b + 1)) }.getOrNull()
    }

    /** Pasta escrita na ficha #nuvem (a pasta ORIGINAL do celular), se tiver. */
    fun pastaDaFicha(leg: String): String? {
        val m = metaNuvem(leg) ?: return null
        val f = m.optString("f").trim().ifBlank { null }
            ?: m.optString("p").replace("\\/", "/").trimEnd('/').substringBeforeLast('/', "").substringAfterLast('/').ifBlank { null }
            ?: return null
        return f.takeIf { it != ORIGINALS_FOLDER && it != WATCHED_FOLDER && it.lowercase() !in TOPICOS_DE_TIPO }
    }

    /**
     * Pasta pelo que está ESCRITO no item (nome do arquivo, legenda, ficha #nuvem, caminho no celular):
     * Pamela → "Pamela vadia", Snapchat → "Snapchat", Status → "Status", Mega → "Mega".
     */
    fun pastaPorPalavra(vararg textos: String?): String? {
        val t = textos.filterNotNull().joinToString(" ").lowercase()
        return when {
            "pamela" in t -> "Pamela vadia"
            "snapchat" in t -> "Snapchat"
            "status" in t -> "Status"
            Regex("(^|[^a-z])mega([^a-z]|$)").containsMatchIn(t) -> "Mega"
            else -> null
        }
    }

    /** Pasta final de um item: a palavra escrita nele manda; senão a pasta que a análise achou. */
    fun pastaFinal(r: Resultado, p: Peca): String? {
        val base = r.pasta[p.chat to p.msg]
        if (base == PUTARIA) return base
        val ci = Db.getCloud(p.chat, p.msg)
        val meta = metaNuvem(p.legenda)
        val palavra = pastaPorPalavra(p.nome, p.legenda, ci?.name, ci?.folder, ci?.path, meta?.optString("f"), meta?.optString("p"))
            ?: return base
        // a análise já achou uma pasta com a mesma palavra (ex.: "Pamela vadia 2", "WhatsApp Status"): fica a dela
        if (base != null && base != SEM_PASTA && base != Topics.ORIGINAIS && pastaPorPalavra(base) == palavra) return base
        return palavra
    }

    /** "Impressão digital" do arquivo: do banco do app ou da ficha #nuvem. */
    fun hashDe(p: Peca): String? = Db.getCloud(p.chat, p.msg)?.hash?.takeIf { it.isNotBlank() } ?: metaNuvem(p.legenda)?.optString("h")?.ifBlank { null }

    fun ehTopicoDePasta(nome: String?): Boolean = nome != null && nome.lowercase() !in TOPICOS_DE_TIPO && nome != Topics.ORIGINAIS && nome != PUTARIA

    class Resultado(
        val quando: Long,
        val celular: List<FotoCel>,
        val nuvem: List<Peca>,
        val topicos: Map<Long, Map<Int, String>>,
        val dest: Long,
        /** pasta de cada mensagem (chat to msg) */
        val pasta: Map<Pair<Long, Long>, String>,
        /** arquivos do celular que ainda não estão no Telegram, por pasta */
        val faltando: Map<String, List<FotoCel>>,
        val jaNaNuvem: Int,
        /** grupos de repetidas no grupo: primeiro = a que fica */
        val repetidasGrupo: List<List<Peca>>,
        val repetidasCelular: List<List<FotoCel>>,
        val foraDoLugar: Int,
        val recuperadas: Int,
        /** fotos/vídeos soltos (fora de álbum) em tópicos que têm 2 ou mais soltos: dá para juntar em álbum */
        val soltas: Set<Pair<Long, Long>> = emptySet(),
        /** itens da galeria que tinham mudado de lugar no Telegram e foram achados */
        val relocalizadas: Int = 0,
        /** itens da galeria que não existem mais em lugar nenhum do Telegram (o backup manda de novo do celular) */
        val sumiram: Int = 0,
        /** fotos/vídeos do celular que estão no Telegram, mas só fora do grupo (Mensagens Salvas, canal antigo): o Organizar traz para o grupo */
        val foraDoGrupo: Int = 0,
        /** de onde saiu a pasta de cada mensagem: banco do app, celular, legenda, tópico */
        val origem: Map<Pair<Long, Long>, String> = emptyMap(),
    ) {
        val apagarGrupo get() = repetidasGrupo.sumOf { it.size - 1 }
        val apagarCelular get() = repetidasCelular.sumOf { it.size - 1 }
        val totalFaltando get() = faltando.values.sumOf { it.size }
    }

    @Volatile var ultimo: Resultado? = null

    private fun melhorPeca(a: Peca, b: Peca): Int {
        // foto "aberta" ganha de documento; depois resolução; depois tamanho
        val fa = if (a.tipo == Peca.FOTO || a.tipo == Peca.VIDEO) 1 else 0; val fb = if (b.tipo == Peca.FOTO || b.tipo == Peca.VIDEO) 1 else 0
        if (fa != fb) return fa - fb
        if (a.pixels != b.pixels) return a.pixels.compareTo(b.pixels)
        return a.bytes.compareTo(b.bytes)
    }

    /** Junta em grupos (união) os pares que [igual] confirma. */
    private fun <T> agrupar(itens: List<T>, pares: List<Pair<T, T>>): List<List<T>> {
        val pai = HashMap<T, T>()
        fun raiz(x: T): T { var r = x; while (pai[r] != null && pai[r] != r) r = pai[r]!!; return r }
        for ((a, b) in pares) { val ra = raiz(a); val rb = raiz(b); if (ra != rb) pai[ra] = rb }
        return itens.filter { pai.containsKey(it) }.groupBy { raiz(it) }.values.filter { it.size > 1 }
    }

    suspend fun analisar(c: Context, aviso: (String) -> Unit): Resultado = coroutineScope {
        val destChat = Repo.ensureDestination().let { Topics.ensureForum(it) }.id
        val chats = (listOf(destChat, Localizador.mensagensSalvas()) + Prefs.allKnownChats()).filter { it != 0L && it != Prefs.secretChatId }.distinct()
        aviso("Conferindo o Telegram…")
        for (ch in chats) runCatching { Repo.pullIndex(ch) }   // o índice salvo no grupo guarda a pasta de cada mensagem
        val completos = HashSet<Long>()
        val (nuvem, topicos) = lerNuvem(chats, aviso, completos)
        val celular = lerCelular(c, aviso)
        aviso("Comparando o celular com o Telegram…")

        // 1) mensagem ↔ arquivo do celular
        val porTamanho = celular.groupBy { it.size }
        val idxCel = Indice(celular.filter { !it.video }) { it.grossa }
        val casou = HashMap<Pair<Long, Long>, FotoCel>()
        val celNaNuvem = HashSet<Long>()
        // 1a) pelo hash já guardado no banco
        val hashCel = HashMap<String, FotoCel>()
        for (f in celular) Db.cachedHash(f.path, f.size, f.mtime)?.let { hashCel[it] = f }
        for (p in nuvem) {
            val ci = Db.getCloud(p.chat, p.msg)
            val f = ci?.hash?.takeIf { it.isNotBlank() }?.let { hashCel[it] }
            if (f != null) { casou[p.chat to p.msg] = f; celNaNuvem += f.id }
        }
        // 1b) vídeo e documento: mesmo tamanho em bytes (o app manda o arquivo original)
        for (p in nuvem) {
            if (casou.containsKey(p.chat to p.msg) || p.tipo == Peca.FOTO) continue
            val f = porTamanho[p.bytes]?.firstOrNull { it.video == (p.tipo == Peca.VIDEO || p.tipo == Peca.DOC_VIDEO) && (p.dur == 0 || it.dur == 0L || kotlin.math.abs(it.dur / 1000 - p.dur) <= 1) }
            if (f != null) { casou[p.chat to p.msg] = f; celNaNuvem += f.id }
        }
        // 1c) foto recomprimida: pela imagem (candidato pela miniatura, confirmado pela de 320 px)
        val semPar = nuvem.filter { it.tipo == Peca.FOTO && !casou.containsKey(it.chat to it.msg) }
        var confere = 0
        val sem = Semaphore(4)
        semPar.chunked(64).forEach { lote ->
            lote.map { p ->
                async {
                    val cands = idxCel.candidatos(p.grossa).filter { Phash.mesmoFormato(it.w, it.h, p.w, p.h) && Phash.correlacao(it.grossa, p.grossa) >= Phash.CAND_MIN }
                    if (cands.isEmpty()) return@async
                    val fina = sem.withPermit { finaNuvem(p) } ?: return@async
                    val melhor = cands.maxByOrNull { Phash.correlacao(it.fina, fina) } ?: return@async
                    if (Phash.correlacao(melhor.fina, fina) >= Phash.IGUAL_MIN) synchronized(casou) { casou[p.chat to p.msg] = melhor; celNaNuvem += melhor.id }
                }
            }.awaitAll()
            confere += lote.size
            aviso("Comparando fotos: $confere de ${semPar.size}")
        }

        // 1d) RELOCALIZAR: item da galeria cujo endereço (chat/mensagem) não existe mais no Telegram
        //     (foi movido de tópico/grupo, copiado e apagado…): acha onde ele está agora e corrige; se não está em lugar nenhum, sai da galeria
        aviso("Relocalizando o que mudou de lugar no Telegram…")
        val existe = nuvem.associateBy { it.chat to it.msg }
        val porUniq = nuvem.filter { it.uniq.isNotBlank() }.groupBy { it.uniq }
        val porNomeTam = nuvem.filter { it.nome.isNotBlank() }.groupBy { it.nome.lowercase() to it.bytes }
        val porTam = nuvem.filter { it.tipo != Peca.FOTO && it.bytes > 0 }.groupBy { it.bytes }
        val pecaDoCel = HashMap<Long, MutableList<Peca>>()
        for ((k, f) in casou) existe[k]?.let { pecaDoCel.getOrPut(f.id) { ArrayList() } += it }
        val hashCelPorHash = hashCel
        val ocupada = HashSet<Pair<Long, Long>>()
        val linhas = chats.flatMap { Db.allForIndex(it) }
        for (ci in linhas) if ((ci.chatId to ci.msgId) in existe) ocupada += ci.chatId to ci.msgId
        var relocalizadas = 0; var sumiram = 0
        Db.transaction {
            for (ci in linhas) {
                val k = ci.chatId to ci.msgId
                if (k in existe) continue
                // só mexe em conversa que foi lida inteira e tem alguma coisa (senão pode ser falha de leitura)
                if (ci.chatId !in completos || nuvem.none { it.chat == ci.chatId }) continue
                fun livre(l: List<Peca>?) = l?.firstOrNull { (it.chat to it.msg) !in ocupada }
                val achou = livre(porUniq[ci.uniqueId.takeIf { it.isNotBlank() }])
                    ?: livre(porNomeTam[ci.name.lowercase() to ci.size])
                    ?: ci.hash.takeIf { it.isNotBlank() }?.let { h -> hashCelPorHash[h]?.let { f -> livre(pecaDoCel[f.id]) } }
                    ?: livre(porTam[ci.size]?.filter { (it.tipo == Peca.VIDEO || it.tipo == Peca.DOC_VIDEO) == ci.isVideo })
                Db.deleteCloud(ci.chatId, ci.msgId)
                if (achou != null) {
                    ocupada += achou.chat to achou.msg
                    Db.putCloud(ci.copy(chatId = achou.chat, msgId = achou.msg, uniqueId = achou.uniq.ifBlank { ci.uniqueId }))
                    relocalizadas++
                } else sumiram++
            }
        }
        if (relocalizadas + sumiram > 0) DiagLog.log("ANALISE", "relocalizadas $relocalizadas, não existem mais $sumiram")

        // 2) pasta de cada mensagem + conserta o banco (pasta/hash) do que perdeu a informação
        val slugs = HashMap<String, String>()
        celular.map { it.pasta }.distinct().forEach { if (it.isNotBlank()) slugs[Classify.slug(it)] = it }
        topicos.values.flatMap { it.values }.filter { ehTopicoDePasta(it) }.forEach { slugs.putIfAbsent(Classify.slug(it), it) }
        val legendaDoAlbum = HashMap<Pair<Long, Long>, String>()
        for (p in nuvem) if (p.album != 0L && p.legenda.isNotBlank()) legendaDoAlbum.putIfAbsent(p.chat to p.album, p.legenda)
        val pasta = HashMap<Pair<Long, Long>, String>()
        val origem = HashMap<Pair<Long, Long>, String>()
        var recuperadas = 0
        val gravar = ArrayList<CloudItem>()
        for (p in nuvem) {
            val k = p.chat to p.msg
            val ci = Db.getCloud(p.chat, p.msg)
            val f = casou[k]
            val nomeTopico = topicos[p.chat]?.get(p.topico)
            if (nomeTopico == PUTARIA) { pasta[k] = PUTARIA; origem[k] = "tópico Putaria"; continue }
            // a ficha #nuvem da legenda é a fonte mais confiável (vale também para os do tópico Originais)
            val daFicha = pastaDaFicha(p.legenda)
            val ehOriginal = nomeTopico == Topics.ORIGINAIS || (ci?.folder == ORIGINALS_FOLDER && !ehTopicoDePasta(nomeTopico))
            if (daFicha != null && ehOriginal) {
                pasta[k] = daFicha; origem[k] = "ficha #nuvem (original)"; continue   // não mexe no banco do original
            }
            if (ehOriginal) { pasta[k] = Topics.ORIGINAIS; origem[k] = "original sem ficha"; continue }
            val doBanco = ci?.folder?.takeIf { it.isNotBlank() && it.lowercase() !in TOPICOS_DE_TIPO && it != WATCHED_FOLDER }
            val daLegenda = (slugDaLegenda(p.legenda) ?: legendaDoAlbum[p.chat to p.album]?.let { slugDaLegenda(it) })
                ?.let { s -> slugs[s] ?: s.replace('_', ' ').replaceFirstChar { it.uppercase() } }
            val doCel = f?.pasta?.ifBlank { null }
            val doTopico = nomeTopico?.takeIf { ehTopicoDePasta(it) }
            val nome = daFicha ?: doBanco ?: doCel ?: daLegenda ?: doTopico ?: SEM_PASTA
            origem[k] = when (nome) {
                daFicha -> "ficha #nuvem"; doBanco -> "banco do app"; doCel -> "mesma foto no celular"; daLegenda -> "legenda do álbum"; doTopico -> "nome do tópico"; else -> "não achou"
            }
            pasta[k] = nome
            if (nome == SEM_PASTA) continue   // não grava nada no banco
            // conserta o banco: a mensagem passa a saber de onde veio (e o backup não manda de novo)
            if (ci == null || ci.hash.isBlank() || ci.folder != nome) {
                val h = f?.let { runCatching { Repo.localHash(LocalItem(it.uri, it.path, it.nome, it.size, it.taken, it.mtime, it.pasta, "", it.mime, it.id, it.dur)) }.getOrNull() }
                gravar += CloudItem(p.msg, p.chat, f?.nome ?: ci?.name ?: p.nome.ifBlank { "item" }, f?.mime ?: ci?.mime ?: p.mime, f?.size ?: ci?.size ?: p.bytes,
                    f?.taken ?: ci?.taken ?: p.data * 1000L, nome, f?.path ?: ci?.path ?: "", h ?: ci?.hash ?: "", null, p.uniq)
                recuperadas++
            }
        }
        Db.transaction { for (g in gravar) Db.putCloud(g.copy(mini = Db.mini(g.chatId, g.msgId))) }
        Db.bump()

        // 3) o que falta (celular → Telegram)
        val faltando = celular.filter { it.id !in celNaNuvem && !Repo.alreadyOnCloud(Db.cachedHash(it.path, it.size, it.mtime) ?: "", it.size, it.nome) }
            .groupBy { it.pasta.ifBlank { "Outros" } }

        // 4) repetidas no grupo (fora Putaria/Originais)
        aviso("Procurando repetidas no grupo…")
        val doGrupo = nuvem.filter { it.chat == destChat && pasta[it.chat to it.msg] !in setOf(PUTARIA, Topics.ORIGINAIS) }
        val pares = ArrayList<Pair<Peca, Peca>>()
        // vídeos: mesmo arquivo (tamanho + duração)
        doGrupo.filter { it.tipo == Peca.VIDEO || it.tipo == Peca.DOC_VIDEO }.groupBy { it.bytes }.values.forEach { g ->
            if (g.size > 1) for (i in 1 until g.size) if (kotlin.math.abs(g[i].dur - g[0].dur) <= 1) pares += g[0] to g[i]
        }
        // fotos: mesmo arquivo exato, ou a mesma imagem (confirmada pela miniatura de 320 px)
        val imgs = doGrupo.filter { it.ehImagem }
        imgs.groupBy { it.uniq }.values.forEach { g -> if (g.size > 1 && g[0].uniq.isNotBlank()) for (i in 1 until g.size) pares += g[0] to g[i] }
        val idxG = Indice(imgs) { it.grossa }
        val candPares = ArrayList<Pair<Peca, Peca>>()
        for (a in imgs) for (b in idxG.candidatos(a.grossa)) {
            if (b.msg <= a.msg || a.uniq == b.uniq) continue
            if (!Phash.mesmoFormato(a.w, a.h, b.w, b.h)) continue
            if (Phash.correlacao(a.grossa, b.grossa) < 0.90f) continue
            candPares += a to b
        }
        var vistos = 0
        candPares.chunked(32).forEach { lote ->
            lote.map { (a, b) ->
                async {
                    val fa = sem.withPermit { finaNuvem(a) }; val fb = sem.withPermit { finaNuvem(b) }
                    if (Phash.correlacao(fa, fb) >= Phash.IGUAL_MIN) synchronized(pares) { pares += a to b }
                }
            }.awaitAll()
            vistos += lote.size
            aviso("Conferindo repetidas no grupo: $vistos de ${candPares.size}")
        }
        val repGrupo = agrupar(doGrupo, pares).map { g -> g.sortedWith { x, y -> melhorPeca(y, x) } }

        // 5) repetidas no celular
        aviso("Procurando repetidas no celular…")
        val paresCel = ArrayList<Pair<FotoCel, FotoCel>>()
        val idxC = Indice(celular) { it.grossa }
        for (a in celular) for (b in idxC.candidatos(a.grossa)) {
            if (b.id <= a.id || a.video != b.video) continue
            if (!Phash.mesmoFormato(a.w, a.h, b.w, b.h)) continue
            if (a.video && kotlin.math.abs(a.dur - b.dur) > 600) continue
            if (Phash.correlacao(a.grossa, b.grossa) < 0.95f) continue
            if (Phash.correlacao(a.fina, b.fina) < Phash.IGUAL_MIN) continue
            paresCel += a to b
        }
        val repCel = agrupar(celular, paresCel).map { g -> g.sortedWith(compareByDescending<FotoCel> { it.pixels }.thenByDescending { it.size }) }

        // 6) fora do lugar (o organizador arruma). Solta (fora de álbum) só conta se tiver outra solta no mesmo tópico para juntar.
        val soltas = nuvem.filter { it.chat == destChat && it.album == 0L && (it.tipo == Peca.FOTO || it.tipo == Peca.VIDEO) }
            .groupBy { it.topico }.values.filter { it.size >= 2 }.flatten().map { it.chat to it.msg }.toHashSet()
        val fora = nuvem.count { p -> precisaMover(p, pasta[p.chat to p.msg] ?: "Outros", destChat, topicos, soltas) }

        val noGrupo = casou.filterKeys { it.first == destChat }.values.map { it.id }.toHashSet()
        val soFora = celNaNuvem.count { it !in noGrupo }
        Resultado(System.currentTimeMillis(), celular, nuvem, topicos, destChat, pasta, faltando, celNaNuvem.size, repGrupo, repCel, fora, recuperadas, soltas,
            relocalizadas, sumiram, soFora, origem)
            .also { ultimo = it }
    }

    /** A mensagem não está do jeito certo: fora do grupo, no tópico errado, solta (fora de álbum) ou foto como documento. */
    fun precisaMover(p: Peca, pasta: String, dest: Long, topicos: Map<Long, Map<Int, String>>, soltas: Set<Pair<Long, Long>>): Boolean {
        if (pasta == PUTARIA || pasta == Topics.ORIGINAIS || pasta == SEM_PASTA) return false
        if (p.chat != dest) return true
        val nome = topicos[p.chat]?.get(p.topico)
        if (!nome.equals(pasta, ignoreCase = true)) return true
        if (p.tipo == Peca.DOC_IMAGEM) return true
        if ((p.chat to p.msg) in soltas) return true
        return false
    }
}
