package br.geracaoai.nuvem.data

/**
 * Detecta cópias repetidas (fotos, vídeos e documentos/originais) e decide o que manter.
 * Chave, nesta ordem: hash do conteúdo, unique id do Telegram + tamanho, nome+tamanho.
 * Fica a cópia mais antiga e, se houver, um documento-original do mesmo arquivo.
 */
data class DupItem(
    val msgId: Long,
    val chatId: Long,
    val name: String,
    val mime: String,
    val size: Long,
    val taken: Long,
    val date: Int,
    val folder: String,
    val hash: String,
    val uniqueId: String,
    val isOriginal: Boolean,
    /** Assinatura visual (16×16) da prévia minúscula do Telegram; null = sem prévia. */
    val fina: ByteArray? = null,
    /** Largura/altura da prévia (para não comparar foto em pé com foto deitada). */
    val w: Int = 0,
    val h: Int = 0,
    /** Impressão do conteúdo do arquivo que está NO Telegram (tamanho + 1º MB + último MB), quando conferida. */
    val conteudo: String = "",
) {
    val isVideo get() = mime.startsWith("video/")
    val isPhoto get() = mime.startsWith("image/")
    val isDoc get() = !isVideo && !isPhoto
}

/** Um arquivo repetido: [fica] = a cópia que ficaria (e o original dela), [sobra] = as cópias a mais. */
data class DupGrupo(val fica: List<DupItem>, val sobra: List<DupItem>) {
    val principal get() = fica.firstOrNull { !it.isOriginal } ?: fica.first()
    val bytesSobra get() = sobra.sumOf { it.size.coerceAtLeast(0) }
}

data class DupPlan(
    val keep: List<DupItem>,
    val delete: List<DupItem>,
    val grupos: List<DupGrupo> = emptyList(),
) {
    val deleteCount get() = delete.size
    val deleteBytes get() = delete.sumOf { it.size.coerceAtLeast(0) }
    val deletePhotos get() = delete.count { it.isPhoto && !it.isOriginal }
    val deleteVideos get() = delete.count { it.isVideo }
    val deleteDocs get() = delete.count { it.isDoc || it.isOriginal }
    val preview: String get() {
        if (delete.isEmpty()) return "Nenhuma duplicada encontrada."
        val parts = ArrayList<String>()
        if (deletePhotos > 0) parts += "$deletePhotos foto" + if (deletePhotos == 1) "" else "s"
        if (deleteVideos > 0) parts += "$deleteVideos vídeo" + if (deleteVideos == 1) "" else "s"
        if (deleteDocs > 0) parts += "$deleteDocs arquivo" + if (deleteDocs == 1) "" else "s"
        val what = if (parts.isEmpty()) "$deleteCount item" + if (deleteCount == 1) "" else "s" else parts.joinToString(", ")
        return "$what duplicados • ${formatSize(deleteBytes)}"
    }
}

object Dedup {
    fun groupKey(item: DupItem): String? {
        if (item.hash.isNotBlank()) return "h:${item.hash}"
        if (item.uniqueId.isNotBlank()) return "u:${item.uniqueId}:${item.size}"
        // nome+tamanho sozinho NÃO é certeza (dois arquivos diferentes podem ter o mesmo nome e tamanho)
        return null
    }

    /**
     * TODAS as chaves exatas do item. Duas cópias são o mesmo arquivo se tiverem QUALQUER chave igual
     * (antes só valia a primeira: se uma cópia tinha hash e a outra não, ou hashes de tipos diferentes, nunca juntava).
     */
    fun groupKeys(item: DupItem): List<String> {
        val ks = ArrayList<String>(3)
        if (item.hash.isNotBlank()) ks += "h:${item.hash}"
        if (item.conteudo.isNotBlank()) ks += "h:${item.conteudo}"
        if (item.uniqueId.isNotBlank()) ks += "u:${item.uniqueId}:${item.size}"
        return ks
    }

    /** Mais antigo primeiro (data da mensagem, depois data da mídia, depois id). */
    fun olderFirst(a: DupItem, b: DupItem): Int {
        val byDate = a.date.compareTo(b.date)
        if (byDate != 0) return byDate
        val ta = if (a.taken > 0) a.taken else Long.MAX_VALUE
        val tb = if (b.taken > 0) b.taken else Long.MAX_VALUE
        val byTaken = ta.compareTo(tb)
        if (byTaken != 0) return byTaken
        return a.msgId.compareTo(b.msgId)
    }

    /** Nome sem extensão e sem o " (1)" que o Android acrescenta ao restaurar, em minúsculas. */
    fun nomeBase(name: String): String {
        var n = name.trim().lowercase()
        val dot = n.lastIndexOf('.')
        if (dot > 0 && n.length - dot in 2..6) n = n.substring(0, dot)
        n = n.replace(Regex("\\s*\\(\\d{1,3}\\)$"), "").replace(Regex("[-_ ](copy|copia|cópia)$"), "").trim()
        return n
    }

    private val NOMES_VAZIOS = setOf("item", "image", "imagem", "photo", "foto", "video", "vídeo", "file", "arquivo",
        "document", "documento", "download", "unnamed", "sem nome", "media", "mídia")

    /** Nome serve para juntar cópias (não é vazio nem genérico tipo "foto"). */
    fun nomeServe(base: String) = base.length >= 3 && base !in NOMES_VAZIOS

    private fun tipo(i: DupItem) = if (i.isVideo) 'v' else if (i.isPhoto) 'f' else 'd'

    /** Mesma data da foto/vídeo (o restaurar guarda a data original, então a cópia restaurada tem a mesma). */
    const val TEMPO_MS = 2_000L
    /** Prévias do Telegram são borradas: com o mesmo nome e a mesma data, 0,97 já é a mesma imagem. */
    const val VISUAL_COM_NOME = 0.97f
    /** Sem o mesmo nome, só junta se for praticamente idêntica. */
    const val VISUAL_SO = 0.990f
    /** Abaixo disso as imagens são diferentes de certeza: nunca junta. */
    const val VISUAL_DIFERENTE = 0.90f

    private fun tempoPerto(a: DupItem, b: DupItem) = a.taken > 0 && b.taken > 0 && kotlin.math.abs(a.taken - b.taken) <= TEMPO_MS
    private fun semData(a: DupItem, b: DupItem) = a.taken <= 0 || b.taken <= 0
    private fun proporcao(a: DupItem, b: DupItem): Float {
        if (a.size <= 0 || b.size <= 0) return 0f
        return minOf(a.size, b.size).toFloat() / maxOf(a.size, b.size)
    }

    /** Semelhança das prévias (−1 = não dá para comparar). */
    fun visual(a: DupItem, b: DupItem): Float {
        val fa = a.fina; val fb = b.fina
        if (fa == null || fb == null || fa.size != fb.size || fa.isEmpty()) return -1f
        if (!Phash.mesmoFormato(a.w, a.h, b.w, b.h)) return 0f
        return Phash.correlacao(fa, fb)
    }

    /**
     * Cópia "quase igual" que a chave exata não pega: a mesma foto/vídeo mandada de novo depois de restaurar
     * (o Telegram recomprime, então o arquivo muda de bytes e de tamanho). Conservador: na dúvida, não junta.
     */
    fun mesmaCoisa(a: DupItem, b: DupItem): Boolean {
        val t = tipo(a)
        if (t != tipo(b) || t == 'd' || a.isOriginal != b.isOriginal) return false
        // certeza absoluta: mesmo nome E mesma data da foto/vídeo E mesma imagem
        val na = nomeBase(a.name)
        if (!nomeServe(na) || na != nomeBase(b.name)) return false
        if (!tempoPerto(a, b)) return false
        val v = visual(a, b)
        return if (t == 'f') v >= VISUAL_COM_NOME
        else proporcao(a, b) >= 0.5f && (v >= VISUAL_COM_NOME || (v < 0f && a.size == b.size))
    }

    /** Junta as cópias do mesmo arquivo: chave exata (hash, id do Telegram, nome+tamanho) e cópias quase iguais. */
    fun agrupar(items: List<DupItem>): List<List<DupItem>> {
        val n = items.size
        val pai = IntArray(n) { it }
        fun raiz(x: Int): Int { var r = x; while (pai[r] != r) { pai[r] = pai[pai[r]]; r = pai[r] }; return r }
        fun unir(a: Int, b: Int) { val ra = raiz(a); val rb = raiz(b); if (ra != rb) pai[maxOf(ra, rb)] = minOf(ra, rb) }
        fun testar(a: Int, b: Int) { if (raiz(a) != raiz(b) && mesmaCoisa(items[a], items[b])) unir(a, b) }

        // 1) chave exata
        val primeiro = HashMap<String, Int>()
        for (i in 0 until n) for (k in groupKeys(items[i])) { val p = primeiro.putIfAbsent(k, i); if (p != null) unir(p, i) }

        // 2) mesmo nome (sem extensão / " (1)"): compara dentro do grupo de nome
        val porNome = HashMap<String, MutableList<Int>>()
        for (i in 0 until n) {
            val d = items[i]; if (tipo(d) == 'd') continue
            val b = nomeBase(d.name); if (!nomeServe(b)) continue
            porNome.getOrPut("${tipo(d)}|$b") { ArrayList() } += i
        }
        for (lista in porNome.values) {
            if (lista.size < 2) continue
            if (lista.size <= 300) {
                for (x in lista.indices) for (y in x + 1 until lista.size) testar(lista[x], lista[y])
            } else {
                // nome muito repetido: só compara com quem tem data perto
                val ord = lista.sortedBy { items[it].taken }
                for (x in ord.indices) { var y = x + 1; while (y < ord.size && y - x <= 40) { testar(ord[x], ord[y]); y++ } }
            }
        }

        // (fotos de nomes diferentes NÃO juntam: fotos tiradas em sequência são parecidas e apagar não tem volta)

        val grupos = LinkedHashMap<Int, MutableList<DupItem>>()
        for (i in 0 until n) grupos.getOrPut(raiz(i)) { ArrayList() } += items[i]
        return grupos.values.toList()
    }

    fun plan(items: List<DupItem>): DupPlan {
        val keep = ArrayList<DupItem>()
        val delete = ArrayList<DupItem>()
        val grupos = ArrayList<DupGrupo>()
        for (g in agrupar(items)) {
            if (g.size == 1) { keep += g[0]; continue }
            val visible = g.filter { !it.isOriginal }.sortedWith(::olderFirst)
            val originals = g.filter { it.isOriginal }.sortedWith(::olderFirst)
            val fica = ArrayList<DupItem>(); val sobra = ArrayList<DupItem>()
            if (visible.isNotEmpty()) {
                fica += visible[0]
                sobra += visible.drop(1)
                if (originals.isNotEmpty()) {
                    // Prefer the original that shares the kept item's hash, else the oldest.
                    val pair = originals.firstOrNull { it.hash.isNotBlank() && it.hash == visible[0].hash } ?: originals[0]
                    fica += pair
                    sobra += originals.filter { it.msgId != pair.msgId || it.chatId != pair.chatId }
                }
            } else {
                fica += originals[0]
                sobra += originals.drop(1)
            }
            keep += fica; delete += sobra
            if (sobra.isNotEmpty()) grupos += DupGrupo(fica, sobra)
        }
        grupos.sortByDescending { it.bytesSobra }
        return DupPlan(keep, delete, grupos)
    }

    /** Evita enfileirar o mesmo hash duas vezes no mesmo backup (ex.: foto na Câmera e no WhatsApp). */
    fun claimHash(seen: MutableSet<String>, hash: String, size: Long): Boolean {
        if (hash.isBlank()) return true
        val k = "$hash:$size"
        if (k in seen) return false
        seen += k
        return true
    }
}
