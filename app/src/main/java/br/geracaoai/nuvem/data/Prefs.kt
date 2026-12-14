package br.geracaoai.nuvem.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

object Prefs {
    private lateinit var p: SharedPreferences
    val raw get() = p
    val theme = MutableStateFlow(0) // 0 sistema, 1 claro, 2 escuro
    fun init(c: Context) { p = c.getSharedPreferences("nuvem", Context.MODE_PRIVATE); theme.value = p.getInt("theme", 0) }
    var apiId: Int get() = p.getInt("api_id", 0); set(v) = p.edit().putInt("api_id", v).apply()
    var apiHash: String get() = p.getString("api_hash", "")!!; set(v) = p.edit().putString("api_hash", v).apply()
    var chatId: Long get() = p.getLong("chat_id", 0); set(v) = p.edit().putLong("chat_id", v).apply()
    var chatTitle: String get() = p.getString("chat_title", "")!!; set(v) = p.edit().putString("chat_title", v).apply()
    var folders: Set<String> get() = p.getStringSet("folders", emptySet())!!; set(v) = p.edit().putStringSet("folders", v).apply()
    /** Backup de todas as fotos e vídeos do aparelho (sem miniaturas). */
    var backupAll: Boolean get() = p.getBoolean("backup_all", true); set(v) = p.edit().putBoolean("backup_all", v).apply()
    /** Depois do backup, pergunta "Liberar X? OK / Cancelar" para apagar do aparelho o que já está no Telegram. */
    /** Pastas inteiras (qualquer tipo de arquivo) escolhidas na aba Arquivos. Caminhos absolutos. */
    var fileFolders: Set<String> get() = p.getStringSet("file_folders", emptySet())!!; set(v) = p.edit().putStringSet("file_folders", v).apply()
    var autoFreeAsk: Boolean get() = p.getBoolean("auto_free_ask", true); set(v) = p.edit().putBoolean("auto_free_ask", v).apply()
    var autoBackup: Boolean get() = p.getBoolean("auto", true); set(v) = p.edit().putBoolean("auto", v).apply()
    var wifiOnly: Boolean get() = p.getBoolean("wifi", true); set(v) = p.edit().putBoolean("wifi", v).apply()
    var chargingOnly: Boolean get() = p.getBoolean("charging", false); set(v) = p.edit().putBoolean("charging", v).apply()
    var lastError: String get() = p.getString("err", "")!!; set(v) = p.edit().putString("err", v).apply()
    var lastBackup: Long get() = p.getLong("last", 0); set(v) = p.edit().putLong("last", v).apply()
    /** Envia a foto (pra ver no Telegram) e também o arquivo original como documento. */
    /** Cópia extra de cada foto como documento: DESLIGADA (o grupo mostrava as fotos como arquivo JPG/WEBP). Chave nova = volta a desligado. */
    var originalPhotos: Boolean get() = p.getBoolean("orig_photos3", false); set(v) = p.edit().putBoolean("orig_photos3", v).apply()
    var indexMsgId: Long get() = p.getLong("index_msg", 0); set(v) = p.edit().putLong("index_msg", v).apply()
    var legacyChatId: Long get() = p.getLong("legacy_chat", 0); set(v) = p.edit().putLong("legacy_chat", v).apply()
    var smartSort: Boolean get() = p.getBoolean("smart_sort", true); set(v) = p.edit().putBoolean("smart_sort", v).apply()
    var instantBackup: Boolean get() = p.getBoolean("instant", true); set(v) = p.edit().putBoolean("instant", v).apply()
    /** 0 = desligado. Depois de X dias, itens já confirmados na nuvem podem sair do celular. */
    var autoFreeDays: Int get() = p.getInt("auto_free_days", 0); set(v) = p.edit().putInt("auto_free_days", v).apply()
    var secretChatId: Long get() = p.getLong("secret_chat", 0); set(v) = p.edit().putLong("secret_chat", v).apply()
    var secretFolders: Set<String> get() = p.getStringSet("secret_folders", emptySet())!!; set(v) = p.edit().putStringSet("secret_folders", v).apply()
    var secretPinHash: String get() = p.getString("secret_pin", "")!!; set(v) = p.edit().putString("secret_pin", v).apply()
    var topicMap: String get() = p.getString("topic_map", "")!!; set(v) = p.edit().putString("topic_map", v).apply()
    fun galleryChats(): List<Long> = allKnownChats()
    fun indexId(chat: Long): Long {
        try {
            val j = JSONObject(p.getString("index_map", "") ?: "")
            if (j.has("$chat")) return j.optLong("$chat")
        } catch (_: Exception) {}
        return if (chat == chatId) indexMsgId else 0L
    }
    fun setIndexId(chat: Long, id: Long) {
        if (chat == chatId) indexMsgId = id
        val j = try { JSONObject(p.getString("index_map", "") ?: "{}") } catch (_: Exception) { JSONObject() }
        j.put("$chat", id)
        p.edit().putString("index_map", j.toString()).apply()
    }
    /** group | forum | channel | saved. Vazio = ainda não escolheu (padrão: grupo). */
    var destKind: String get() = p.getString("dest_kind", "")!!; set(v) = p.edit().putString("dest_kind", v).apply()
    /** Se true, alreadyOnCloud só considera o destino atual (reenviar o que está em outro chat). */
    var resendExisting: Boolean get() = p.getBoolean("resend_existing", false); set(v) = p.edit().putBoolean("resend_existing", v).apply()
    var knownChats: Set<String> get() = p.getStringSet("known_chats", emptySet())!!; set(v) = p.edit().putStringSet("known_chats", v).apply()
    fun rememberChat(id: Long) { if (id != 0L) knownChats = knownChats + id.toString() }
    fun destChats(): List<Long> = listOf(chatId, legacyChatId, secretChatId).filter { it != 0L }.distinct()
    fun allKnownChats(): List<Long> = (destChats() + knownChats.mapNotNull { it.toLongOrNull() }).filter { it != 0L }.distinct()
    fun clearDest() { if (chatId != 0L) rememberChat(chatId); chatId = 0; chatTitle = ""; indexMsgId = 0; topicMap = ""; destKind = destKind }
    fun clearAccount() { clearDest(); secretChatId = 0; secretFolders = emptySet(); knownChats = emptySet(); legacyChatId = 0 }
    fun setTheme(v: Int) { p.edit().putInt("theme", v).apply(); theme.value = v }
}

/** Preferências da aba Assistidos e do controle de parada. */
object Prefs2 {
    private val p get() = Prefs.raw
    /** true = usuário apertou "Parar"; nada recomeça sozinho até "Retomar". */
    var backupPaused: Boolean get() = p.getBoolean("paused", false); set(v) = p.edit().putBoolean("paused", v).commit().let {}
    var watchedPaused: Boolean get() = p.getBoolean("wpaused", false); set(v) = p.edit().putBoolean("wpaused", v).commit().let {}
    /** Tópicos por tipo (Fotos / Vídeos / MEGA / Arquivos) em vez de um tópico por álbum do celular. */
    /** Não existe mais tópico Fotos/Vídeos: cada coisa vai para o tópico da pasta dela. */
    var topicosPorTipo: Boolean get() = false; set(@Suppress("UNUSED_PARAMETER") v) {}
    var watchedEnabled: Boolean get() = p.getBoolean("wenabled", false); set(v) = p.edit().putBoolean("wenabled", v).apply()
    var watchedTree: String get() = p.getString("wtree", "")!!; set(v) = p.edit().putString("wtree", v).apply()
    var iconsPurged: Boolean get() = p.getBoolean("icons_purged", false); set(v) = p.edit().putBoolean("icons_purged", v).apply()
    var watchedLast: Long get() = p.getLong("wlast", 0); set(v) = p.edit().putLong("wlast", v).apply()
    var watchedError: String get() = p.getString("werr", "")!!; set(v) = p.edit().putString("werr", v).apply()
    var batteryGuideDismissed: Boolean get() = p.getBoolean("batt_guide_done", false); set(v) = p.edit().putBoolean("batt_guide_done", v).apply()
}

object FolderRoots {
    private const val KEY = "folder_roots"
    fun forBucket(bucket: String): Set<String> {
        if (bucket.isBlank()) return emptySet()
        return try {
            val j = JSONObject(Prefs.raw.getString(KEY, "{}") ?: "{}")
            val a = j.optJSONArray(bucket) ?: return emptySet()
            (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } }.toSet()
        } catch (_: Exception) { emptySet() }
    }
    fun add(more: Map<String, Set<String>>) {
        if (more.isEmpty()) return
        try {
            val j = JSONObject(Prefs.raw.getString(KEY, "{}") ?: "{}")
            for ((b, rels) in more) {
                val set = HashSet<String>()
                val a = j.optJSONArray(b)
                if (a != null) for (i in 0 until a.length()) a.optString(i).takeIf { it.isNotBlank() }?.let { set += it }
                set += rels
                val n = org.json.JSONArray()
                set.forEach { n.put(it) }
                j.put(b, n)
            }
            Prefs.raw.edit().putString(KEY, j.toString()).apply()
        } catch (_: Exception) {}
    }
}

object RestoreStore {
    private const val QUEUE = "restore_queue"
    private const val DONE = "restore_done"
    private const val PRIORITY = "backup_priority_paths"
    val queue = kotlinx.coroutines.flow.MutableStateFlow<List<RestoreLogic.Task>>(emptyList())

    // Fila e "já restaurados" ficam num arquivo só deles: antes ficavam junto com as configurações,
    // e uma pasta grande deixava TODO salvamento de configuração lento (o app travava).
    private val own: android.content.SharedPreferences? get() = try {
        val ctx = br.geracaoai.nuvem.App.instance
        ctx.getSharedPreferences("nuvem_restore", android.content.Context.MODE_PRIVATE)
    } catch (_: Throwable) { null }
    private val io = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "restore-save").apply { isDaemon = true } }
    private val agendado = java.util.concurrent.atomic.AtomicBoolean(false)
    private val doneSet: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
    @Volatile private var carregado = false

    @Synchronized private fun garantir() {
        if (carregado) return
        val o = own
        try {
            // muda do arquivo antigo pro novo, uma vez só
            val velhaFila = Prefs.raw.getString(QUEUE, null)
            val velhosFeitos = Prefs.raw.getStringSet(DONE, null)
            if (o != null && (velhaFila != null || velhosFeitos != null)) {
                o.edit().apply {
                    if (velhaFila != null && !o.contains(QUEUE)) putString(QUEUE, velhaFila)
                    if (velhosFeitos != null) putStringSet(DONE, HashSet(velhosFeitos) + (o.getStringSet(DONE, emptySet()) ?: emptySet()))
                }.commit()
                Prefs.raw.edit().remove(QUEUE).remove(DONE).apply()
            }
        } catch (_: Exception) {}
        try { doneSet += (o?.getStringSet(DONE, emptySet()) ?: emptySet()) } catch (_: Exception) {}
        if (queue.value.isEmpty()) queue.value = RestoreLogic.fromJson(try { o?.getString(QUEUE, "[]") } catch (_: Exception) { "[]" })
        carregado = true
    }

    fun load() { garantir() }

    /** Pastas onde a restauração desta vez salvou (pra dizer onde achar). */
    val pastasDestaVez = java.util.concurrent.ConcurrentHashMap<String, Int>()
    fun anotarPasta(p: String) { pastasDestaVez.merge(p, 1) { a, b -> a + b } }

    var pausado: Boolean
        get() = try { own?.getBoolean("pausado", false) ?: false } catch (_: Exception) { false }
        set(v) { try { own?.edit()?.putBoolean("pausado", v)?.apply() } catch (_: Exception) {} }

    /** Muda uma tarefa da fila (pelo código), sem perder o que entrou na fila enquanto isso. */
    @Synchronized fun atualizar(key: String, f: (RestoreLogic.Task) -> RestoreLogic.Task) {
        garantir()
        val l = queue.value.toMutableList()
        val i = l.indexOfFirst { it.key == key }
        if (i < 0) return
        l[i] = f(l[i])
        save(l)
    }

    /** Atualiza na hora pra tela; grava no disco no máximo a cada 1,5 s, fora da tela. */
    fun save(list: List<RestoreLogic.Task>) {
        garantir()
        queue.value = list
        if (agendado.compareAndSet(false, true)) io.schedule({ agendado.set(false); gravar() }, 1500, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /** Grava já (fim da restauração). */
    fun flush() { try { io.submit { gravar() }.get(10, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) {} }

    private fun gravar() {
        val o = own ?: return
        try {
            val feitos = synchronized(doneSet) { HashSet(doneSet) }
            o.edit().putString(QUEUE, RestoreLogic.toJson(queue.value)).putStringSet(DONE, feitos).apply()
        } catch (_: Exception) {}
    }

    @Synchronized fun enqueue(items: List<RestoreLogic.Task>) { save(RestoreLogic.enqueue(loadOr(), items)) }

    fun loadOr(): List<RestoreLogic.Task> { garantir(); return queue.value }

    fun isRestored(chatId: Long, msgId: Long): Boolean { garantir(); return RestoreLogic.restoreKey(chatId, msgId) in doneSet }

    // Impressão digital de cada arquivo que veio do Telegram pela restauração: o backup nunca manda de novo.
    private const val VEIO = "restaurados_hash"
    private val veioSet: MutableSet<String> by lazy {
        java.util.Collections.synchronizedSet(HashSet<String>().apply { try { addAll(own?.getStringSet(VEIO, emptySet()) ?: emptySet()) } catch (_: Exception) {} })
    }
    fun anotarRestaurado(hash: String) {
        if (hash.isBlank() || !veioSet.add(hash)) return
        try { val copia = synchronized(veioSet) { HashSet(veioSet) }; own?.edit()?.putStringSet(VEIO, copia)?.apply() } catch (_: Exception) {}
    }
    fun foiRestaurado(hash: String): Boolean = hash.isNotBlank() && hash in veioSet

    fun markKeyDone(chatId: Long, msgId: Long) {
        garantir()
        if (doneSet.add(RestoreLogic.restoreKey(chatId, msgId)) && agendado.compareAndSet(false, true))
            io.schedule({ agendado.set(false); gravar() }, 1500, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    var priorityPaths: Set<String>
        get() = try { Prefs.raw.getStringSet(PRIORITY, emptySet()) ?: emptySet() } catch (_: Exception) { emptySet() }
        set(v) { try { Prefs.raw.edit().putStringSet(PRIORITY, v).apply() } catch (_: Exception) {} }
}
