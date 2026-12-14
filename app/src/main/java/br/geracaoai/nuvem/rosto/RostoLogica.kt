package br.geracaoai.nuvem.rosto

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * "Buscar por rosto": regras puras (testáveis na JVM). Limiares do Player Inteligente (PessoasLogica / Agrupamento),
 * calibrados no LFW com SFace int8: com a MÉDIA de vários quadros, 0,55 deu 0 atribuições erradas; rosto de uma foto
 * só chega a ~0,56 em impostores, por isso exige 0,60 quando o rosto veio de uma imagem única.
 */
object RostoLogica {
    /** Muda quando o modelo ou o jeito de extrair muda: o cache antigo deixa de valer. */
    const val VERSAO_MODELO = 3

    /** Rosto que veio de 2+ quadros (média) contra a pessoa: mesmo valor do Player (LIMIAR_ATRIBUIR). */
    const val FORTE = 0.55f
    /** Rosto de uma imagem só (miniatura/foto): mais exigente, impostores chegam a ~0,56. */
    const val FORTE_UNICO = 0.60f
    /** Daqui até o "forte": aparece separado como "Parecidos (talvez)". */
    const val PARECIDO = 0.45f
    /** Abaixo disso o rosto é claramente de outra pessoa: não vale a busca funda. */
    const val CANDIDATO_MIN = 0.30f
    /** Mesmo valor do Player p/ juntar rostos da mesma pessoa (trilha). */
    const val MESMA_PESSOA = 0.55f

    /** Referência: um quadro a cada ~1 s, no máximo 40 por vídeo. */
    const val REF_PASSO_MS = 1000L
    const val REF_MAX_QUADROS = 40
    /** Busca funda: poucos quadros por vídeo, lidos em pedaços do Telegram. */
    const val FUNDO_QUADROS = 8
    /** Quantos rostos (os melhores) da pessoa entram na média. */
    const val MAX_REF = 24

    /** Miniatura (~320 px): aceita rosto menor que o Player (56 px) e um pouco menos nítido. */
    const val LARGURA_MIN_MINI = 24f
    const val NITIDEZ_MIN_MINI = 15f

    /** Um rosto guardado: embedding normalizado e de quantas observações (quadros) ele é a média. */
    class Face(val emb: FloatArray, val n: Int)

    /** Rosto achado numa referência (p/ a pessoa escolher qual é ela). */
    class Obs(val emb: FloatArray, val score: Float, val nitidez: Float) {
        val qualidade: Float get() = score * (1f + nitidez / 200f)
    }

    /** Pessoa achada nas referências: índices das observações, do melhor rosto para o pior. */
    class Grupo(val centro: FloatArray, val membros: List<Int>)

    // ---------------- plano de quadros ----------------

    /** Instantes (ms) dos quadros de um vídeo de referência: ~1 por segundo, espalhados, no máximo [max]. */
    fun planoReferencia(durMs: Long, passoMs: Long = REF_PASSO_MS, max: Int = REF_MAX_QUADROS): List<Long> {
        if (durMs <= 0L) return listOf(0L)
        val n = (durMs / passoMs).toInt().coerceIn(1, max)
        return List(n) { k -> durMs * (2 * k + 1) / (2L * n) }
    }

    /**
     * Instantes (ms) da busca funda: [n] pontos espalhados, lidos fora de ordem (meio primeiro)
     * p/ que, se parar cedo, já tenha olhado o vídeo todo por alto.
     */
    /** Quantos quadros olhar num vídeo: 1 a cada 2 s, no mínimo [FUNDO_QUADROS], no máximo 90 (vídeo de 3 min = 90 quadros). */
    fun quadrosPara(durMs: Long): Int = (durMs / 2000L).toInt().coerceIn(FUNDO_QUADROS, 90)

    fun planoFundo(durMs: Long, n: Int = quadrosPara(durMs)): List<Long> {
        if (durMs <= 0L || n <= 0) return emptyList()
        val base = List(n) { k -> durMs * (2 * k + 1) / (2L * n) }
        return ordemEspalhada(n).map { base[it] }
    }

    /** 0..n-1 em ordem "do meio para as pontas, alternando" (ex.: 4 → 2,0,3,1). */
    fun ordemEspalhada(n: Int): List<Int> {
        if (n <= 0) return emptyList()
        val out = ArrayList<Int>(n); val usados = BooleanArray(n)
        fun add(i: Int) { if (i in 0 until n && !usados[i]) { usados[i] = true; out += i } }
        add(n / 2)
        var passo = n
        while (out.size < n) {
            passo = (passo / 2).coerceAtLeast(1)
            var i = 0
            while (i < n) { add(i); i += passo }
        }
        return out
    }

    // ---------------- embeddings ----------------

    /** Média normalizada (centroide). null se vazio. */
    fun media(embs: List<FloatArray>): FloatArray? {
        if (embs.isEmpty()) return null
        val s = FloatArray(embs[0].size)
        for (e in embs) for (k in s.indices) s[k] += e[k]
        return RostoMat.normalizar(s)
    }

    /**
     * Junta rostos da mesma pessoa (guloso pelo centroide, como o Player). Grupos ordenados do que tem mais
     * rostos (e melhores) para o que tem menos.
     */
    fun agrupar(obs: List<Obs>, limiar: Float = MESMA_PESSOA): List<Grupo> {
        val ordem = obs.indices.sortedByDescending { obs[it].qualidade }
        val grupos = ArrayList<MutableList<Int>>(); val somas = ArrayList<FloatArray>()
        for (i in ordem) {
            val e = obs[i].emb
            var melhor = -1; var bs = limiar
            for (g in grupos.indices) { val c = RostoMat.cos(RostoMat.normalizar(somas[g]), e); if (c >= bs) { bs = c; melhor = g } }
            if (melhor < 0) { grupos += mutableListOf(i); somas += e.copyOf() }
            else { grupos[melhor] += i; val s = somas[melhor]; for (k in s.indices) s[k] += e[k] }
        }
        return grupos.indices.map { Grupo(RostoMat.normalizar(somas[it]), grupos[it]) }
            .sortedWith(compareByDescending<Grupo> { it.membros.size }.thenByDescending { g -> g.membros.sumOf { obs[it].qualidade.toDouble() } })
    }

    /** Os [max] melhores rostos do grupo escolhido viram a "pessoa" (média). */
    fun pessoa(obs: List<Obs>, grupo: Grupo, max: Int = MAX_REF): FloatArray? =
        media(grupo.membros.sortedByDescending { obs[it].qualidade }.take(max).map { obs[it].emb })

    /** Rostos de vários quadros do MESMO item (vídeo) → uma [Face] por pessoa (média + quantos quadros). */
    fun trilhas(embs: List<FloatArray>): List<Face> {
        val g = agrupar(embs.map { Obs(it, 1f, 0f) })
        return g.map { Face(it.centro, it.membros.size) }
    }

    // ---------------- comparação ----------------

    /** Maior similaridade entre a pessoa e os rostos do item (e de quantos quadros veio esse rosto). null = sem rosto. */
    fun melhor(pessoa: FloatArray, faces: List<Face>): Pair<Float, Int>? {
        var bs = -2f; var bn = 0
        for (f in faces) { val c = RostoMat.cos(pessoa, f.emb); if (c > bs) { bs = c; bn = f.n } }
        return if (faces.isEmpty()) null else bs to bn
    }

    enum class Nivel { FORTE, PARECIDO, NADA }

    fun classificar(sim: Float, n: Int): Nivel = when {
        sim >= (if (n >= 2) FORTE else FORTE_UNICO) -> Nivel.FORTE
        sim >= PARECIDO -> Nivel.PARECIDO
        else -> Nivel.NADA
    }

    /** Vale olhar mais quadros/foto maior? Sem rosto na miniatura, ou rosto que pode ser a pessoa mas não deu certeza. */
    fun precisaFundo(m: Pair<Float, Int>?): Boolean {
        if (m == null) return true
        return classificar(m.first, m.second) != Nivel.FORTE && m.first >= CANDIDATO_MIN
    }

    class Pontuado<T>(val item: T, val sim: Float, val n: Int) { val nivel get() = classificar(sim, n) }

    /** Separa em (certeza, parecidos), cada um do mais parecido para o menos. O resto fica de fora. */
    fun <T> ordenar(l: List<Pontuado<T>>): Pair<List<Pontuado<T>>, List<Pontuado<T>>> {
        val s = l.sortedByDescending { it.sim }
        return s.filter { it.nivel == Nivel.FORTE } to s.filter { it.nivel == Nivel.PARECIDO }
    }

    // ---------------- cache ----------------

    /** [qtd][n, 128 floats]... little-endian. Lista vazia = "olhei e não tem rosto". */
    fun codificar(faces: List<Face>): ByteArray {
        val dim = faces.firstOrNull()?.emb?.size ?: 0
        val b = ByteBuffer.allocate(8 + faces.size * (4 + dim * 4)).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(faces.size); b.putInt(dim)
        for (f in faces) { b.putInt(f.n); for (x in f.emb) b.putFloat(x) }
        return b.array()
    }

    fun decodificar(a: ByteArray?): List<Face>? {
        if (a == null || a.size < 8) return null
        return try {
            val b = ByteBuffer.wrap(a).order(ByteOrder.LITTLE_ENDIAN)
            val q = b.int; val dim = b.int
            if (q < 0 || dim < 0 || a.size != 8 + q * (4 + dim * 4)) return null
            List(q) { val n = b.int; Face(FloatArray(dim) { b.float }, n) }
        } catch (_: Exception) { null }
    }

    // ---------------- tela ----------------

    /** 1240 → "1.240". */
    fun milhar(n: Int): String = String.format(Locale("pt", "BR"), "%,d", n)

    fun progresso(feitos: Int, total: Int): String = "Analisando ${milhar(feitos)} de ${milhar(total)}"

    /** Tamanho de foto do Telegram mais perto de [alvo] px (lado maior) sem passar; senão o menor acima. Devolve o índice. */
    fun escolherTamanho(lados: List<Int>, alvo: Int = 1280): Int {
        if (lados.isEmpty()) return -1
        val ate = lados.indices.filter { lados[it] in 1..alvo }
        if (ate.isNotEmpty()) return ate.maxByOrNull { lados[it] }!!
        return lados.indices.minByOrNull { lados[it] }!!
    }
}
