package br.geracaoai.nuvem.tg

import br.geracaoai.nuvem.data.ChatHistoryWalk
import br.geracaoai.nuvem.data.EscolhaTopico
import br.geracaoai.nuvem.data.Prefs
import br.geracaoai.nuvem.data.TopicoLogica
import br.geracaoai.nuvem.data.floodWaitSeconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.drinkless.tdlib.TdApi

/**
 * Lê direto do Telegram (só leitura: nunca envia, encaminha nem apaga) os grupos da conta, os tópicos de um grupo
 * e as fotos/vídeos de um tópico. Não usa o índice do backup.
 */
object TgTopicos {
    class Grupo(val id: Long, val titulo: String, val forum: Boolean, val doBackup: Boolean)
    class Topico(val id: Int, val nome: String, val cor: Int, val geral: Boolean)

    /** Grupos e supergrupos da conta (e canais que o app usa como backup), os do backup primeiro. */
    suspend fun grupos(): List<Grupo> = withContext(Dispatchers.IO) {
        repeat(10) {
            try { Td.send(TdApi.LoadChats(TdApi.ChatListMain(), 100), 15_000) } catch (_: Exception) { return@repeat }
        }
        val ids = try { Td.send(TdApi.GetChats(TdApi.ChatListMain(), 1000), 30_000).chatIds } catch (_: Exception) { longArrayOf() }
        val doBackup = Prefs.allKnownChats().filter { it != Prefs.secretChatId }.toSet()
        val todos = (ids.toList() + doBackup).distinct().filter { it != Prefs.secretChatId }
        val out = ArrayList<Grupo>()
        for (id in todos) {
            val c = try { Td.send(TdApi.GetChat(id), 15_000) } catch (_: Exception) { continue }
            when (val t = c.type) {
                is TdApi.ChatTypeSupergroup -> {
                    if (t.isChannel && id !in doBackup) continue
                    val forum = try { Td.send(TdApi.GetSupergroup(t.supergroupId), 15_000).isForum } catch (_: Exception) { false }
                    out += Grupo(id, c.title ?: "", forum, id in doBackup)
                }
                is TdApi.ChatTypeBasicGroup -> out += Grupo(id, c.title ?: "", false, id in doBackup)
                else -> {}
            }
        }
        TopicoLogica.ordenarGrupos(out, { it.titulo }, { it.doBackup }, { it.forum })
    }

    /** TODOS os tópicos do grupo (paginado até o fim). */
    suspend fun topicos(chat: Long): List<Topico> = withContext(Dispatchers.IO) {
        val out = ArrayList<Topico>(); val vistos = HashSet<Int>()
        var od = 0; var om = 0L; var ot = 0; var paginas = 0
        while (true) {
            val page = try { Td.send(TdApi.GetForumTopics(chat, "", od, om, ot, 100), 20_000) } catch (e: TdException) {
                val s = floodWaitSeconds(e.message) ?: if (e.code == 429) 5 else null
                if (s != null) { delay((s + 1) * 1000L); continue }
                if (out.isEmpty()) throw e else break
            }
            paginas++
            val lista = page.topics ?: emptyArray()
            var novos = 0
            for (t in lista) {
                val i = t.info ?: continue
                if (vistos.add(i.forumTopicId)) { novos++; out += Topico(i.forumTopicId, i.name ?: "", i.icon?.color ?: 0x6FB9F0, i.isGeneral) }
            }
            val antes = Triple(od, om, ot)
            od = page.nextOffsetDate; om = page.nextOffsetMessageId; ot = page.nextOffsetForumTopicId
            if (!TopicoLogica.continuarTopicos(lista.size, novos, antes, Triple(od, om, ot), paginas)) break
        }
        out.sortedWith(compareBy<Topico>({ !it.geral }, { TopicoLogica.semAcento(it.nome) }))
    }

    /** Mime da foto/vídeo da mensagem, ou null se não é foto nem vídeo. */
    fun mimeMidia(m: TdApi.Message): String? = when (val c = m.content) {
        is TdApi.MessagePhoto -> "image/jpeg"
        is TdApi.MessageVideo -> c.video?.mimeType?.ifBlank { null } ?: "video/mp4"
        is TdApi.MessageDocument -> c.document?.mimeType?.takeIf { TopicoLogica.ehFotoOuVideo(it) }
        else -> null
    }

    /**
     * Passa por TODAS as fotos e vídeos do tópico (ou do grupo inteiro, [EscolhaTopico.inteiro]), do mais novo
     * para o mais antigo, chamando [cada] uma por uma (não guarda as mensagens na memória). Devolve quantas achou.
     */
    suspend fun cadaMidia(e: EscolhaTopico, parar: () -> Boolean = { false }, aviso: (Int) -> Unit = {}, cada: (TdApi.Message) -> Unit): Int = withContext(Dispatchers.IO) {
        val vistos = HashSet<Long>()
        var achou = 0; var from = 0L; var vazias = 0; var paginas = 0; var erros = 0
        while (!parar()) {
            val r = try {
                if (!e.inteiro) Td.send(TdApi.GetForumTopicHistory(e.chatId, e.topicoId, from, 0, 100), 30_000)
                else Td.send(TdApi.GetChatHistory().apply { chatId = e.chatId; fromMessageId = from; offset = 0; limit = 100; onlyLocal = false }, 30_000)
            } catch (ex: TdException) {
                val s = floodWaitSeconds(ex.message) ?: if (ex.code == 429) 5 else null
                if (s != null) { delay((s + 1) * 1000L); continue }
                if (++erros <= 2 && ex.code == 408) { delay(2_000); continue }
                if (paginas == 0) throw ex else break
            }
            val msgs = r.messages ?: emptyArray()
            for (m in msgs) if (vistos.add(m.id) && mimeMidia(m) != null) { achou++; cada(m) }
            aviso(achou)
            val s = ChatHistoryWalk.next(from, vazias, msgs.map { it.id }.toLongArray(), true, 0, paginas, maxPages = 20_000)
            from = s.nextFromId; vazias = s.emptyRounds; paginas = s.pages
            if (s.done) break
        }
        achou
    }

    // ---- última escolha de cada tela ----
    fun lembrar(chave: String): EscolhaTopico? = TopicoLogica.decodificar(Prefs.raw.getString("topico_$chave", null))
    fun guardar(chave: String, e: EscolhaTopico) { Prefs.raw.edit().putString("topico_$chave", TopicoLogica.codificar(e)).apply() }
}
