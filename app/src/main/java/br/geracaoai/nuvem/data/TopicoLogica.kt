package br.geracaoai.nuvem.data

import java.text.Normalizer
import java.util.Locale

/**
 * Escolha de grupo → tópico (usada no "Buscar por rosto" e nas "Duplicadas"). Puro, testável.
 * [topicoId] 0 = o grupo inteiro.
 */
data class EscolhaTopico(val chatId: Long, val chatTitulo: String, val topicoId: Int, val topicoNome: String) {
    val inteiro: Boolean get() = topicoId == 0
    val rotulo: String get() = if (inteiro) "$chatTitulo (grupo inteiro)" else "$chatTitulo › $topicoNome"
}

object TopicoLogica {
    private const val SEP = '\u001F'

    /** Para guardar a última escolha numa preferência. */
    fun codificar(e: EscolhaTopico): String =
        listOf(e.chatId.toString(), e.topicoId.toString(), e.chatTitulo.replace(SEP, ' '), e.topicoNome.replace(SEP, ' ')).joinToString(SEP.toString())

    fun decodificar(s: String?): EscolhaTopico? {
        if (s.isNullOrBlank()) return null
        val p = s.split(SEP)
        if (p.size != 4) return null
        val chat = p[0].toLongOrNull() ?: return null
        val top = p[1].toIntOrNull() ?: return null
        if (chat == 0L || top < 0) return null
        return EscolhaTopico(chat, p[2], top, p[3])
    }

    fun semAcento(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase(Locale.ROOT)

    /** Ordem da lista de grupos: os do backup do app primeiro, depois os com tópicos, depois por nome (sem acento). */
    fun <T> ordenarGrupos(l: List<T>, titulo: (T) -> String, doBackup: (T) -> Boolean, forum: (T) -> Boolean): List<T> =
        l.sortedWith(compareBy<T>({ !doBackup(it) }, { !forum(it) }, { semAcento(titulo(it)) }))

    /** Filtro da caixa de busca da lista (ignora acento e maiúscula: "patrimonio" acha "Patrimônio"). */
    fun combina(titulo: String, busca: String): Boolean = busca.isBlank() || semAcento(busca.trim()) in semAcento(titulo)

    /**
     * Paginação de GetForumTopics: continua enquanto veio tópico novo e o cursor andou.
     * [cursorAntes]/[cursorDepois] = (offsetDate, offsetMessageId, offsetForumTopicId).
     */
    fun continuarTopicos(veio: Int, novos: Int, cursorAntes: Triple<Int, Long, Int>, cursorDepois: Triple<Int, Long, Int>, paginas: Int, maxPaginas: Int = 500): Boolean =
        veio > 0 && novos > 0 && cursorDepois != cursorAntes && cursorDepois != Triple(0, 0L, 0) && paginas < maxPaginas

    /** Foto ou vídeo (inclusive mandado como arquivo) pelo mime. */
    fun ehFotoOuVideo(mime: String): Boolean = mime.startsWith("image/") || mime.startsWith("video/")
}
