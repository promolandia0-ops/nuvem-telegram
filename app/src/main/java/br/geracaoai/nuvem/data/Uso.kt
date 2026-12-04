package br.geracaoai.nuvem.data

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicInteger

/**
 * Prioridade pra quem está usando: enquanto uma foto ou vídeo está aberto na tela, o backup,
 * a restauração e a busca de putaria esperam entre um item e outro, pra internet ficar pra você.
 */
object Uso {
    private val telas = AtomicInteger(0)
    val vendoAgora = MutableStateFlow(false)
    val vendo: Boolean get() = telas.get() > 0

    fun entrou() { vendoAgora.value = telas.incrementAndGet() > 0 }
    fun saiu() { vendoAgora.value = telas.updateAndGet { (it - 1).coerceAtLeast(0) } > 0 }

    /** Espera a pessoa fechar a foto/vídeo (no máximo [maxMs]). */
    suspend fun esperarLivre(maxMs: Long = 180_000, parar: () -> Boolean = { false }) {
        val fim = System.currentTimeMillis() + maxMs
        while (vendo && !parar() && System.currentTimeMillis() < fim) delay(600)
    }

    /** Prioridades de download no Telegram (1 = por último, 32 = na frente de tudo). */
    const val PRIO_VER = 32
    const val PRIO_MINIATURA = 24
    const val PRIO_VIZINHA = 12
    const val PRIO_FUNDO = 2
}
