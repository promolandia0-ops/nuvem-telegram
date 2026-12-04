package br.geracaoai.nuvem.data

import br.geracaoai.nuvem.tg.Td
import br.geracaoai.nuvem.tg.TdException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.drinkless.tdlib.TdApi

/**
 * Acha uma foto/vídeo da galeria quando ela não está mais no endereço salvo (chat/mensagem).
 * Procura SEMPRE primeiro nas Mensagens Salvas (onde o backup sempre jogou tudo), depois no grupo e nos outros chats.
 * Compara pelo arquivo do Telegram (mesmo arquivo = mesmo id único, mesmo numa cópia) e por nome + tamanho.
 */
object Localizador {
    private class Mapa(val porUniq: Map<String, Peca>, val porNomeTam: Map<Pair<String, Long>, Peca>)
    private val mapas = HashMap<Long, Mapa>()
    private val inteiros = HashSet<Long>()
    private val trava = Mutex()
    @Volatile private var salvas = 0L

    /** Id das Mensagens Salvas (e garante que elas entram na galeria e na análise). */
    suspend fun mensagensSalvas(): Long {
        if (salvas != 0L) return salvas
        val id = runCatching { Repo.savedMessages().id }.getOrDefault(0L)
        if (id != 0L) { salvas = id; if (id.toString() !in Prefs.knownChats) Prefs.rememberChat(id) }
        return id
    }

    private suspend fun mapa(chat: Long): Mapa = mapas[chat] ?: run {
        val ok = HashSet<Long>()
        val (pecas, _) = Patrimonio.lerNuvem(listOf(chat), {}, ok)
        if (chat in ok) inteiros += chat
        Mapa(pecas.filter { it.uniq.isNotBlank() }.associateBy { it.uniq },
            pecas.filter { it.nome.isNotBlank() }.associateBy { it.nome.lowercase() to it.bytes }).also { mapas[chat] = it }
    }

    /** Esquece o que leu (depois de organizar/apagar). */
    fun esquecer() { mapas.clear(); inteiros.clear() }

    /** Todas as conversas foram lidas por inteiro (só aí dá para dizer que algo "não existe em lugar nenhum"). */
    fun leuTudo(): Boolean = mapas.isNotEmpty() && mapas.keys.all { it in inteiros }

    /** Onde [ci] está agora: (chat, mensagem), ou null se não está em lugar nenhum. */
    suspend fun achar(ci: CloudItem): Pair<Long, Long>? = trava.withLock {
        val ordem = (listOf(mensagensSalvas(), Prefs.chatId) + Prefs.allKnownChats()).filter { it != 0L && it != Prefs.secretChatId }.distinct()
        for (chat in ordem) {
            val m = runCatching { mapa(chat) }.getOrNull() ?: continue
            val p = ci.uniqueId.takeIf { it.isNotBlank() }?.let { m.porUniq[it] }
                ?: ci.name.takeIf { it.isNotBlank() }?.let { m.porNomeTam[it.lowercase() to ci.size] }
            if (p != null && !(p.chat == ci.chatId && p.msg == ci.msgId)) {
                DiagLog.log("LOCALIZAR", "${ci.name}: estava em ${ci.chatId}/${ci.msgId}, achado em ${p.chat}/${p.msg}")
                return@withLock p.chat to p.msg
            }
        }
        null
    }

    /** GetMessage; se a mensagem não existe mais ali, acha onde ela está (Mensagens Salvas primeiro) e corrige o banco. */
    suspend fun mensagem(ci: CloudItem, pegar: suspend (Long, Long) -> TdApi.Message): TdApi.Message = try {
        pegar(ci.chatId, ci.msgId)
    } catch (e: TdException) {
        if (e.code != 404 && !(e.message ?: "").contains("not found", true)) throw e
        val (chat, msg) = achar(ci) ?: throw e
        val m = pegar(chat, msg)
        runCatching {
            Db.transaction {
                Db.deleteCloud(ci.chatId, ci.msgId)
                if (!Db.hasMsg(chat, msg)) Db.putCloud(ci.copy(chatId = chat, msgId = msg, mini = ci.mini ?: Repo.remoteOf(m)?.mini))
            }
        }
        m
    }
}
