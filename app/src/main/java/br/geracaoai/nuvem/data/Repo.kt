package br.geracaoai.nuvem.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Environment
import android.provider.MediaStore
import android.util.Size
import br.geracaoai.nuvem.tg.Td
import br.geracaoai.nuvem.tg.TdException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.drinkless.tdlib.TdApi
import java.io.File
import java.io.FileOutputStream

data class Freeable(val items: List<LocalItem>, val bytes: Long)

/** Arquivo de vídeo pronto para o player (id da sessão atual + tamanho real). */
data class Playable(
    val fileId: Int, val size: Long, val mime: String, val name: String,
    val uniqueId: String, val remoteId: String, val path: String, val complete: Boolean,
)

/** Arquivo remoto de uma mensagem (foto maior, vídeo ou documento). */
data class RemoteFile(val file: TdApi.File, val name: String, val mime: String, val mini: ByteArray?, val isPhoto: Boolean, val uniqueId: String = "")

object Repo {
    private val fundoScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    /** Motivo da última falha de cada item (pra mostrar em vez de só "falhou"). */
    val ultimoErro = java.util.concurrent.ConcurrentHashMap<Pair<Long, Long>, String>()

    const val CHANNEL_TITLE = "Nuvem"
    private val reconcileLock = Mutex()
    @Volatile private var lastReconcileAt = 0L

    fun docOf(m: TdApi.Message): TdApi.Document? = (m.content as? TdApi.MessageDocument)?.document

    fun captionOf(m: TdApi.Message): String? = when (val c = m.content) {
        is TdApi.MessageDocument -> c.caption?.text
        is TdApi.MessagePhoto -> c.caption?.text
        is TdApi.MessageVideo -> c.caption?.text
        is TdApi.MessageAnimation -> c.caption?.text
        else -> null
    }

    fun largestPhoto(photo: TdApi.Photo?): TdApi.PhotoSize? =
        photo?.sizes?.maxByOrNull { it.width.toLong() * it.height }

    fun thumbPhoto(photo: TdApi.Photo?): TdApi.PhotoSize? {
        val sizes = photo?.sizes ?: return null
        return sizes.filter { it.width in 160..800 }.minByOrNull { kotlin.math.abs(it.width - 320) }
            ?: sizes.minByOrNull { it.width.toLong() * it.height }
    }

    fun remoteOf(m: TdApi.Message): RemoteFile? = when (val c = m.content) {
        is TdApi.MessageDocument -> c.document?.document?.let {
            RemoteFile(it, c.document.fileName ?: "", c.document.mimeType ?: "", c.document.minithumbnail?.data, false, it.remote?.uniqueId ?: "")
        }
        is TdApi.MessagePhoto -> largestPhoto(c.photo)?.let { s ->
            RemoteFile(s.photo, "", "image/jpeg", c.photo.minithumbnail?.data, true, s.photo.remote?.uniqueId ?: "")
        }
        is TdApi.MessageVideo -> c.video?.video?.let {
            RemoteFile(it, c.video.fileName ?: "", c.video.mimeType ?: "video/mp4", c.video.minithumbnail?.data, false, it.remote?.uniqueId ?: "")
        }
        is TdApi.MessageAnimation -> c.animation?.animation?.let {
            RemoteFile(it, c.animation.fileName ?: "", c.animation.mimeType ?: "", c.animation.minithumbnail?.data, false, it.remote?.uniqueId ?: "")
        }
        else -> null
    }

    fun fileOf(m: TdApi.Message): TdApi.File? = remoteOf(m)?.file

    fun thumbFileOf(m: TdApi.Message): TdApi.File? = when (val c = m.content) {
        is TdApi.MessageDocument -> c.document.thumbnail?.file
        is TdApi.MessageVideo -> c.video.thumbnail?.file
        is TdApi.MessageAnimation -> c.animation.thumbnail?.file
        is TdApi.MessagePhoto -> thumbPhoto(c.photo)?.photo
        else -> null
    }

    // ---------- Destino ----------
    /** Carrega a lista de chats. O 404 do TDLib significa "não há mais", não é erro. */
    suspend fun loadChatList() {
        repeat(8) {
            try { Td.send(TdApi.LoadChats(TdApi.ChatListMain(), 100), 15_000) }
            catch (e: TdException) { if (e.code == 404) return else return }
        }
    }

    suspend fun findNuvemChats(): List<TdApi.Chat> {
        loadChatList()
        val ids = try { Td.send(TdApi.SearchChats().apply { query = CHANNEL_TITLE; limit = 50 }, 20_000).chatIds } catch (_: TdException) { longArrayOf() }
        return ids.toList().mapNotNull { id -> try { Td.send(TdApi.GetChat(id), 15_000) } catch (_: Exception) { null } }
            .filter { it.title.equals(CHANNEL_TITLE, true) && it.type is TdApi.ChatTypeSupergroup }
    }
    suspend fun findNuvemChannels(): List<TdApi.Chat> = findNuvemChats()

    /** Um grupo/canal da conta em que você pode guardar: o tipo dele e se você é dono. */
    data class MeuGrupo(val chat: TdApi.Chat, val tipo: String, val dono: Boolean)

    /**
     * TODOS os grupos e canais em que esta conta é dona ou administradora (qualquer nome) — para usar um grupo que
     * já existe, inclusive um que foi passado de outra conta. Grupos com tópicos e "Nuvem" aparecem primeiro.
     */
    suspend fun meusGrupos(): List<MeuGrupo> = withContext(Dispatchers.IO) {
        loadChatList()
        val ids = try { Td.send(TdApi.GetChats(TdApi.ChatListMain(), 500), 30_000).chatIds } catch (_: Exception) { longArrayOf() }
        val out = ArrayList<MeuGrupo>()
        for (id in ids) {
            val c = try { Td.send(TdApi.GetChat(id), 15_000) } catch (_: Exception) { continue }
            when (val t = c.type) {
                is TdApi.ChatTypeSupergroup -> {
                    val sg = try { Td.send(TdApi.GetSupergroup(t.supergroupId), 15_000) } catch (_: Exception) { continue }
                    val st = sg.status
                    val dono = st is TdApi.ChatMemberStatusCreator
                    val admin = st is TdApi.ChatMemberStatusAdministrator
                    if (!dono && !admin) continue
                    val tipo = if (t.isChannel) DestKind.CHANNEL else if (sg.isForum) DestKind.FORUM else DestKind.GROUP
                    out += MeuGrupo(c, tipo, dono)
                }
                is TdApi.ChatTypeBasicGroup -> {
                    val bg = try { Td.send(TdApi.GetBasicGroup(t.basicGroupId), 15_000) } catch (_: Exception) { continue }
                    val dono = bg.status is TdApi.ChatMemberStatusCreator
                    if (!dono && bg.status !is TdApi.ChatMemberStatusAdministrator) continue
                    out += MeuGrupo(c, DestKind.GROUP, dono)
                }
                else -> {}
            }
        }
        out.sortedWith(compareBy<MeuGrupo>({ it.tipo != DestKind.FORUM }, { !it.chat.title.contains(CHANNEL_TITLE, true) }, { !it.dono }, { it.chat.title.lowercase() }))
    }
    /**
     * Cria um destino no Telegram tentando, nesta ordem: grupo com tópicos, grupo comum, canal.
     * Contas novas muitas vezes não podem criar canal, mas ainda criam grupo. Se tudo falhar,
     * o erro vem traduzido (restrição, flood, etc.).
     */
    suspend fun createSupergroup(title: String, description: String, welcome: Boolean = true): TdApi.Chat {
        data class Mode(val forum: Boolean, val channel: Boolean)
        val modes = listOf(Mode(true, false), Mode(false, false), Mode(false, true))
        var last: Exception? = null
        for (mode in modes) {
            try {
                val chat = Td.send(TdApi.CreateNewSupergroupChat().apply {
                    this.title = title; isForum = mode.forum; isChannel = mode.channel; this.description = description
                }, 30_000)
                try { Td.send(TdApi.OpenChat(chat.id), 15_000) } catch (_: Exception) {}
                if (welcome) try { sendWelcome(chat.id) } catch (_: Exception) {}
                return chat
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: TdException) {
                last = e
                if (e.code == 429) break
            } catch (e: Exception) { last = e }
        }
        throw TdException((last as? TdException)?.code ?: 0, describeCreateError(last ?: Exception("Não foi possível criar o destino.")))
    }

    private suspend fun sendWelcome(chatId: Long) {
        val tmp = Td.send(TdApi.SendMessage().apply {
            this.chatId = chatId
            inputMessageContent = TdApi.InputMessageText().apply { text = TdApi.FormattedText("☁️ Nuvem pronto", emptyArray()) }
            options = sendOpts()
        }, 20_000)
        try { Td.awaitSend(tmp.id) } catch (_: Exception) {}
    }

    suspend fun createForum(): TdApi.Chat = createDestination(DestKind.FORUM)
    suspend fun createChannel(): TdApi.Chat = createDestination(DestKind.CHANNEL)
    suspend fun createGroup(): TdApi.Chat = createDestination(DestKind.GROUP)
    suspend fun createSecretChat(): TdApi.Chat = createSupergroup("Nuvem Secreto", "Álbum secreto do app Nuvem. Não apague.")

    /** Cria exatamente o tipo pedido (grupo, grupo com tópicos, canal ou Mensagens Salvas). */
    suspend fun createDestination(kind: String): TdApi.Chat {
        Prefs.destKind = kind
        if (kind == DestKind.SAVED) return savedMessages().also { Prefs.destKind = DestKind.SAVED }
        val desc = "Backup de fotos e vídeos (app Nuvem). Não apague."
        val forum = kind == DestKind.FORUM
        val channel = kind == DestKind.CHANNEL
        return try {
            val chat = Td.send(TdApi.CreateNewSupergroupChat().apply {
                title = CHANNEL_TITLE; isForum = forum; isChannel = channel; description = desc
            }, 30_000)
            try { Td.send(TdApi.OpenChat(chat.id), 15_000) } catch (_: Exception) {}
            try { sendWelcome(chat.id) } catch (_: Exception) {}
            chat
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            throw TdException((e as? TdException)?.code ?: 0, describeCreateError(e))
        }
    }
    suspend fun savedMessages(): TdApi.Chat { val me = Td.send(TdApi.GetMe(), 20_000); return Td.send(TdApi.CreatePrivateChat(me.id, false), 20_000) }
    fun useChat(c: TdApi.Chat) {
        if (Prefs.chatId != 0L && Prefs.chatId != c.id) {
            Prefs.rememberChat(Prefs.chatId)
            if (Prefs.legacyChatId == 0L) Prefs.legacyChatId = Prefs.chatId
            Prefs.indexMsgId = 0; Prefs.topicMap = ""
        }
        Prefs.chatId = c.id; Prefs.chatTitle = c.title
        Prefs.rememberChat(c.id)
    }

    /** Garante um destino válido: reabre o salvo, ou acha/cria o grupo “Nuvem” com tópicos. */
    suspend fun ensureDestination(): TdApi.Chat {
        loadChatList()
        val id = Prefs.chatId
        var chat: TdApi.Chat? = null
        if (id != 0L) {
            try {
                chat = Td.send(TdApi.GetChat(id), 20_000)
                Prefs.chatTitle = chat.title
                try { Td.send(TdApi.OpenChat(id), 15_000) } catch (_: Exception) {}
            } catch (e: Exception) {
                if (e is TdException && !ChatHistoryWalk.isMissingChat(e.code, e.message) && e.code != 408) throw e
            }
        }
        if (chat == null) {
            val existing = try { findNuvemChats().firstOrNull() } catch (_: Exception) { null }
            if (existing != null) {
                useChat(existing); try { Td.send(TdApi.OpenChat(existing.id), 15_000) } catch (_: Exception) {}
                chat = existing
            } else {
                val created = createDestination(DestKind.effective())
                useChat(created)
                try { Td.send(TdApi.OpenChat(created.id), 15_000) } catch (_: Exception) {}
                chat = created
            }
        }
        return Dest.prepare(chat!!)
    }

    suspend fun ensureSecretDestination(): TdApi.Chat {
        val id = Prefs.secretChatId
        if (id != 0L) {
            try {
                val c = Td.send(TdApi.GetChat(id), 20_000)
                try { Td.send(TdApi.OpenChat(id), 15_000) } catch (_: Exception) {}
                val type = c.type as? TdApi.ChatTypeSupergroup
                if (type != null && !type.isChannel) {
                    try {
                        val sg = Td.send(TdApi.GetSupergroup(type.supergroupId), 15_000)
                        if (!sg.isForum) Td.send(TdApi.ToggleSupergroupIsForum(type.supergroupId, true, true), 20_000)
                    } catch (_: Exception) {}
                }
                return c
            } catch (e: Exception) {
                if (e is TdException && !ChatHistoryWalk.isMissingChat(e.code, e.message) && e.code != 408) throw e
            }
        }
        val created = createSecretChat()
        Prefs.secretChatId = created.id
        try { Td.send(TdApi.OpenChat(created.id), 15_000) } catch (_: Exception) {}
        return created
    }

    // ---------- Índice da nuvem ----------
    fun isIndexMessage(m: TdApi.Message): Boolean {
        val d = (m.content as? TdApi.MessageDocument)?.document ?: return false
        return Meta.isIndexName(d.fileName)
    }

    fun toCloud(m: TdApi.Message): CloudItem? {
        if (isIndexMessage(m)) return null
        val r = remoteOf(m) ?: return null
        val meta = Meta.parse(captionOf(m))
        val known = if (meta == null) Db.getCloud(m.chatId, m.id) else null
        if (meta == null && known != null && known.hash.isNotBlank()) {
            return known.copy(mini = known.mini ?: r.mini, uniqueId = known.uniqueId.ifBlank { r.uniqueId })
        }
        val folder = when {
            meta?.original == true -> ORIGINALS_FOLDER
            !meta?.folder.isNullOrBlank() -> meta!!.folder
            known != null && known.folder.isNotBlank() -> known.folder
            else -> "Outros"
        }
        return CloudItem(
            m.id, m.chatId,
            meta?.name?.ifBlank { null } ?: known?.name?.ifBlank { null } ?: r.name.ifBlank { "item" },
            meta?.mime?.ifBlank { null } ?: known?.mime?.ifBlank { null } ?: r.mime,
            meta?.size?.takeIf { it > 0 } ?: known?.size?.takeIf { it > 0 } ?: r.file.size,
            meta?.taken?.takeIf { it > 0 } ?: known?.taken?.takeIf { it > 0 } ?: (m.date * 1000L),
            folder,
            meta?.path?.ifBlank { null } ?: known?.path ?: "",
            meta?.hash?.ifBlank { null } ?: known?.hash ?: "",
            r.mini ?: known?.mini,
            r.uniqueId.ifBlank { known?.uniqueId ?: "" },
        )
    }

    fun remember(msg: TdApi.Message, meta: Meta) {
        val r = remoteOf(msg)
        val folder = if (meta.original) ORIGINALS_FOLDER else meta.folder.ifBlank { "Outros" }
        Db.putCloud(CloudItem(msg.id, msg.chatId, meta.name, meta.mime.ifBlank { r?.mime ?: "" }, meta.size,
            meta.taken, folder, meta.path, meta.hash, r?.mini, r?.uniqueId ?: ""))
        Db.bump()
    }

    /** Sincroniza o histórico do destino (e do canal antigo, se houver). Se [full], refaz tudo. */
    suspend fun syncIndex(full: Boolean = false, onProgress: ((Int) -> Unit)? = null) = withContext(Dispatchers.IO) {
        val dest = try { ensureDestination() } catch (e: Exception) {
            if (Prefs.chatId == 0L) return@withContext else throw e
        }
        val chats = (listOf(dest.id) + Prefs.allKnownChats()).filter { it != 0L }.distinct()
        for (chat in chats) {
            if (full) Db.clearCloud(chat)
            try { pullIndex(chat) } catch (_: Exception) {}
            val topics = try { Topics.list(chat) } catch (_: Exception) { emptyList() }
            if (topics.isNotEmpty()) {
                for (tp in topics) walkMessages(chat, full, tp.forumTopicId, onProgress)
            } else walkMessages(chat, full, 0, onProgress)
        }
    }

    private suspend fun walkMessages(chat: Long, full: Boolean, topicId: Int, onProgress: ((Int) -> Unit)?) {
        var from = 0L; var emptyRounds = 0; var pages = 0
        while (true) {
            val r = try {
                if (topicId != 0) Td.send(TdApi.GetForumTopicHistory(chat, topicId, from, 0, 100), 20_000)
                else Td.send(TdApi.GetChatHistory().apply { chatId = chat; fromMessageId = from; offset = 0; limit = 100; onlyLocal = false }, 20_000)
            } catch (e: TdException) {
                if (ChatHistoryWalk.isMissingChat(e.code, e.message)) break
                if (e.code == 408 && from == 0L && pages == 0) {
                    val s = ChatHistoryWalk.next(from, emptyRounds, longArrayOf(), full, 0, pages)
                    emptyRounds = s.emptyRounds; pages = s.pages
                    if (s.done) break else continue
                }
                throw e
            }
            val msgs = r.messages ?: emptyArray()
            var known = 0
            for (m in msgs) {
                if (!full && Db.hasMsg(chat, m.id)) known++
                toCloud(m)?.let { Db.putCloud(it) }
            }
            if (msgs.isNotEmpty()) Db.bump()
            onProgress?.invoke(pages + 1)
            val s = ChatHistoryWalk.next(from, emptyRounds, msgs.map { it.id }.toLongArray(), full, known, pages)
            from = s.nextFromId; emptyRounds = s.emptyRounds; pages = s.pages
            if (s.done) break
        }
    }

    // ---------- Upload ----------
    fun localHash(i: LocalItem): String {
        Db.cachedHash(i.path, i.size, i.mtime)?.let { return it }
        if (i.mediaId > 0) Db.cachedHash("mid:${i.mediaId}", i.size, i.mtime)?.let { h ->
            Db.cacheHash(i.path, i.size, i.mtime, h)
            return h
        }
        val h = try { Hash.quick(File(i.path)) } catch (e: Exception) {
            DiagLog.log("HASH", "leitura direta falhou, tentando pelo Android: ${i.name}", e)
            Hash.quickUri(br.geracaoai.nuvem.App.instance, i.uri, i.size)
        }
        Db.cacheHash(i.path, i.size, i.mtime, h)
        if (i.mediaId > 0) Db.cacheHash("mid:${i.mediaId}", i.size, i.mtime, h)
        return h
    }

    fun thumbFor(c: Context, i: LocalItem): File? {
        if (i.mime.startsWith("video/")) videoThumb(i.path, c.cacheDir)?.let { return it }
        return try {
            val bmp = c.contentResolver.loadThumbnail(i.uri, Size(320, 320), null)
            val f = File(c.cacheDir, "thumb_${i.path.hashCode()}.jpg")
            FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }; f
        } catch (_: Exception) { if (i.mime.startsWith("video/")) null else imageThumb(i.path, c.cacheDir) }
    }

    private fun safeCacheDir(dir: File): File {
        val p = dir.absolutePath
        if ("/DCIM/" in p || "/Pictures/" in p || "/Movies/" in p || "/Download/" in p) return try { Td.cacheDir() } catch (_: Exception) { dir }
        return dir
    }

    private fun imageThumb(path: String, dir: File): File? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0) return null
            val sample = (maxOf(bounds.outWidth, bounds.outHeight) / 320).coerceAtLeast(1)
            val bmp = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            val f = File(safeCacheDir(dir), "thumb_${path.hashCode()}.jpg")
            FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }; f
        } catch (_: Exception) { null }
    }

    private fun videoThumb(path: String, dir: File): File? {
        val r = MediaMetadataRetriever()
        val outDir = safeCacheDir(dir)
        return try {
            r.setDataSource(path)
            val b = r.getScaledFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 320) ?: r.frameAtTime ?: return null
            val f = File(outDir, "vthumb_${path.hashCode()}.jpg")
            FileOutputStream(f).use { b.compress(Bitmap.CompressFormat.JPEG, 80, it) }; f
        } catch (_: Exception) { null } finally { try { r.release() } catch (_: Exception) {} }
    }

    private fun imageSize(path: String): Pair<Int, Int> {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, o)
        return (o.outWidth.coerceAtLeast(0)) to (o.outHeight.coerceAtLeast(0))
    }

    private fun inputThumb(thumb: File?): TdApi.InputThumbnail? {
        if (thumb == null || !thumb.exists()) return null
        val (w, h) = imageSize(thumb.absolutePath)
        return TdApi.InputThumbnail().apply {
            this.thumbnail = TdApi.InputFileLocal(thumb.absolutePath)
            width = w.takeIf { it > 0 } ?: 320
            height = h.takeIf { it > 0 } ?: 320
        }
    }

    /** Duração (s), largura e altura do vídeo, respeitando rotação. */
    fun videoInfo(path: String): Triple<Int, Int, Int> {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(path)
            val dur = ((r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000L).toInt().coerceAtLeast(0)
            var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) { val tmp = w; w = h; h = tmp }
            Triple(dur, w, h)
        } catch (_: Exception) { Triple(0, 0, 0) } finally { try { r.release() } catch (_: Exception) {} }
    }

    fun metaOf(i: LocalItem, hash: String, original: Boolean = false) =
        Meta(hash, i.size, i.taken, i.name, i.mime, i.bucket, i.relPath + i.name, original)

    fun mediaHints(i: LocalItem): Triple<Long, Int, Int> {
        return if (i.mime.startsWith("video/") || Meta.mimeFromName(i.name).startsWith("video/")) {
            val (dur, w, h) = videoInfo(i.path)
            Triple(dur * 1000L, w, h)
        } else {
            val (w, h) = imageSize(i.path)
            Triple(0L, w, h)
        }
    }

    fun captionFor(i: LocalItem, folder: String, original: Boolean = false) =
        Classify.shortCaption(i.taken, folder, original)

    /** Envia como foto ou vídeo (vídeo no arquivo original). Originais de foto sobem depois, em álbum de documentos. */
    suspend fun upload(c: Context, i: LocalItem, hash: String, onProgress: (Float) -> Unit, chatId: Long = Prefs.chatId, topicId: Int = 0, folder: String = i.bucket): TdApi.Message {
        val thumb = thumbFor(c, i)
        try {
            return uploadFile(i.path, i.size, captionFor(i, folder), thumb, onProgress, i.mime, c.cacheDir, meta = metaOf(i, hash), chatId = chatId, topicId = topicId)
        } finally { thumb?.delete() }
    }

    /**
     * Agrupa na ordem recebida (já deve estar por data): mídia (foto+vídeo) em lotes de até 10
     * e documentos em lotes de até 10, sem misturar os dois tipos no mesmo grupo.
     */
    fun chunksForAlbum(items: List<Pair<LocalItem, String>>): List<List<Pair<LocalItem, String>>> {
        val out = ArrayList<List<Pair<LocalItem, String>>>()
        val media = ArrayList<Pair<LocalItem, String>>()
        val docs = ArrayList<Pair<LocalItem, String>>()
        fun flushMedia() { if (media.isNotEmpty()) { out += media.toList(); media.clear() } }
        fun flushDocs() { if (docs.isNotEmpty()) { out += docs.toList(); docs.clear() } }
        for (p in items) {
            val kind = Meta.sendKind(p.first.mime.ifBlank { Meta.mimeFromName(p.first.name) }, p.first.size)
            if (kind == SendKind.DOCUMENT) {
                flushMedia(); docs += p; if (docs.size == 10) flushDocs()
            } else {
                flushDocs(); media += p; if (media.size == 10) flushMedia()
            }
        }
        flushMedia(); flushDocs(); return out
    }

    /** Já está na nuvem (hash, ou nome+tamanho se o hash ainda não estiver no índice). */
    fun alreadyOnCloud(hash: String, size: Long, name: String = ""): Boolean {
        if (Prefs.resendExisting) {
            val chat = Prefs.chatId
            if (hash.isNotBlank() && (Db.anyByHashInChat(chat, hash, size) != null || Db.anyByHashInChat(chat, hash) != null)) return true
            if (name.isNotBlank() && name != "item" && Db.anyByNameSizeInChat(chat, name, size) != null) return true
            return false
        }
        if (hash.isNotBlank() && (Db.anyByHash(hash, size) != null || Db.anyByHash(hash) != null)) return true
        if (name.isNotBlank() && name != "item" && Db.anyByNameSize(name, size) != null) return true
        return false
    }

    /** Envia um lote (álbum de até 10). Itens com erro de imagem saem da fila para o fim, sem contar como enviados. */
    suspend fun uploadGroup(c: Context, batch: List<Pair<LocalItem, String>>, onProgress: (Int, Float) -> Unit, chatId: Long = Prefs.chatId, topicId: Int = 0, folder: String = batch.first().first.bucket): UploadResult {
        val fresh = batch.filter { !alreadyOnCloud(it.second, it.first.size, it.first.name) }
        if (fresh.isEmpty()) return UploadResult()
        if (fresh.size <= 1) {
            val (i, h) = fresh.first()
            return uploadOrDefer(c, i, h, { onProgress(0, it) }, chatId, topicId, folder)
        }
        val thumbs = fresh.map { thumbFor(c, it.first) }
        try {
            val contents = fresh.mapIndexed { idx, (i, _) ->
                val kind = Meta.sendKind(i.mime.ifBlank { Meta.mimeFromName(i.name) }, i.size)
                val cap = if (idx == 0) captionFor(i, folder) else ""
                buildContent(kind, i.path, cap, thumbs[idx])
            }
            val metas = fresh.map { (i, h) -> metaOf(i, h) }
            var timedOut = false
            val started = try { startAlbum(contents, chatId, topicId) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: TdException) {
                if (e.code == 408) { timedOut = true; null } else null
            } catch (_: Exception) { null }
            if (started != null) {
                try {
                    awaitAlbum(started, onProgress, metas, chatId)
                    if (Prefs.originalPhotos) maybeUploadOriginals(c, fresh, chatId, topicId)
                    return UploadResult(sent = fresh)
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) {
                    if (isCancel(e) || Prefs2.backupPaused) throw e
                    // álbum falhou (ex.: IMAGE_PROCESS_FAILED): envia um a um e adia só o que quebrar
                }
            } else if (timedOut) {
                val recovered = recoverAlbum(chatId, topicId, metas)
                if (recovered != null && recovered.size >= fresh.size) {
                    if (Prefs.originalPhotos) maybeUploadOriginals(c, fresh, chatId, topicId)
                    return UploadResult(sent = fresh)
                }
            }
            return uploadEachOrDefer(c, fresh, onProgress, chatId, topicId, folder)
        } finally { thumbs.forEach { it?.delete() } }
    }

    private suspend fun maybeUploadOriginals(c: Context, fresh: List<Pair<LocalItem, String>>, chatId: Long, topicId: Int) {
        val need = fresh.filter { (i, h) ->
            i.mime.startsWith("image/") && Db.originalByHash(chatId, h) == null && Db.anyByHash(h)?.folder != ORIGINALS_FOLDER
        }
        if (need.isNotEmpty()) try { uploadOriginalAlbum(c, need, { _, _ -> }, chatId, Topics.idOriginais(chatId, topicId)) } catch (_: Exception) {}
    }

    private suspend fun uploadOrDefer(c: Context, i: LocalItem, h: String, onProgress: (Float) -> Unit, chatId: Long, topicId: Int, folder: String): UploadResult {
        if (alreadyOnCloud(h, i.size, i.name)) return UploadResult()
        return try {
            upload(c, i, h, onProgress, chatId, topicId, folder)
            UploadResult(sent = listOf(i to h))
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            if (isCancel(e) || Prefs2.backupPaused) throw e
            UploadResult(deferred = listOf(DeferredUpload(i, h, e.message ?: "Falha no envio", folder, chatId, topicId)))
        }
    }

    private suspend fun uploadEachOrDefer(c: Context, fresh: List<Pair<LocalItem, String>>, onProgress: (Int, Float) -> Unit, chatId: Long, topicId: Int, folder: String): UploadResult {
        val sent = ArrayList<Pair<LocalItem, String>>()
        val deferred = ArrayList<DeferredUpload>()
        for ((idx, pair) in fresh.withIndex()) {
            val (i, h) = pair
            if (alreadyOnCloud(h, i.size, i.name)) { sent += pair; continue }
            val r = uploadOrDefer(c, i, h, { onProgress(idx, it) }, chatId, topicId, folder)
            sent += r.sent; deferred += r.deferred
        }
        return UploadResult(sent, deferred)
    }

    /** Segunda tentativa, no fim da fila: JPEG redimensionado e, se precisar, o original como documento. Não marca como enviado se falhar. */
    suspend fun retryDeferred(c: Context, list: List<DeferredUpload>, onProgress: (Int, Int, String) -> Unit): List<DeferredUpload> {
        val still = ArrayList<DeferredUpload>()
        list.forEachIndexed { idx, d ->
            onProgress(idx + 1, list.size, d.item.name)
            if (alreadyOnCloud(d.hash, d.item.size, d.item.name)) return@forEachIndexed
            if (!File(d.item.path).isFile) { DiagLog.log("BACKUP", "saiu da fila (não existe mais): ${d.item.path}"); return@forEachIndexed }
            val folder = d.folder
            var jpeg: File? = null
            val thumb = try { thumbFor(c, d.item) } catch (_: Exception) { null }
            try {
                if (d.item.mime.startsWith("image/") || Meta.mimeFromName(d.item.name).startsWith("image/")) {
                    jpeg = transcodeJpeg(d.item.path, c.cacheDir)
                    if (jpeg != null) {
                        try {
                            uploadFile(jpeg.absolutePath, jpeg.length(), captionFor(d.item, folder), thumb, { }, "image/jpeg", c.cacheDir, meta = metaOf(d.item, d.hash), chatId = d.chatId, topicId = d.topicId)
                            if (Prefs.originalPhotos) try { uploadOriginalAlbum(c, listOf(d.item to d.hash), { _, _ -> }, d.chatId, Topics.idOriginais(d.chatId, d.topicId)) } catch (_: Exception) {}
                            return@forEachIndexed
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: Exception) { if (isCancel(e) || Prefs2.backupPaused) throw e }
                        // ainda como FOTO, menor (nunca como documento: no grupo vira arquivo e não foto)
                        jpeg.delete(); jpeg = transcodeJpeg(d.item.path, c.cacheDir, 1600)
                        if (jpeg != null) {
                            uploadFile(jpeg.absolutePath, jpeg.length(), captionFor(d.item, folder), thumb, { }, "image/jpeg", c.cacheDir, meta = metaOf(d.item, d.hash), chatId = d.chatId, topicId = d.topicId)
                            return@forEachIndexed
                        }
                    }
                }
                uploadFile(d.item.path, d.item.size, captionFor(d.item, folder), thumb, { }, d.item.mime, c.cacheDir, forceDocument = true, meta = metaOf(d.item, d.hash), chatId = d.chatId, topicId = d.topicId)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                if (isCancel(e) || Prefs2.backupPaused) throw e
                still += d.copy(error = e.message ?: d.error)
            } finally {
                jpeg?.delete(); thumb?.delete()
            }
        }
        return still
    }

    /** Converte uma foto (inclui HEIC) para JPEG com lado máximo 2560 px, só para o Telegram aceitar. O original não é alterado. */
    fun transcodeJpeg(src: String, dir: File, maxSide: Int = ImageProcess.JPEG_MAX_SIDE): File? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(src, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            val sample = (longest / maxSide).coerceAtLeast(1)
            val bmp = BitmapFactory.decodeFile(src, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            val scaled = if (maxOf(bmp.width, bmp.height) > maxSide) {
                val s = maxSide.toFloat() / maxOf(bmp.width, bmp.height)
                val w = (bmp.width * s).toInt().coerceAtLeast(1)
                val h = (bmp.height * s).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bmp, w, h, true)
            } else bmp
            val out = File(dir, "nuvem_tx_${src.hashCode()}.jpg")
            FileOutputStream(out).use { scaled.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            if (scaled !== bmp) scaled.recycle()
            bmp.recycle()
            out.takeIf { it.exists() && it.length() > 0 }
        } catch (_: Exception) { null }
    }

    /** Depois do último item do tópico/álbum, marca o nome. */
    suspend fun sendAlbumMarker(album: String, chatId: Long = Prefs.chatId, topicId: Int = 0) {
        Td.send(TdApi.SendMessage().apply {
            this.chatId = chatId
            this.topicId = Topics.topic(topicId)
            inputMessageContent = TdApi.InputMessageText().apply { text = TdApi.FormattedText(Meta.albumTitle(album), emptyArray()) }
            options = sendOpts()
        })
    }

    suspend fun sendSummary(text: String, chatId: Long = Prefs.chatId) {
        val topic = Topics.generalId(chatId)
        Td.send(TdApi.SendMessage().apply {
            this.chatId = chatId
            this.topicId = Topics.topic(topic)
            inputMessageContent = TdApi.InputMessageText().apply { this.text = TdApi.FormattedText(text, emptyArray()) }
            options = sendOpts()
        }, 20_000)
    }

    /** Originais das fotos, em álbum de documentos (até 10), logo após o álbum de mídia. Sem legenda e sem resposta. */
    suspend fun uploadOriginalAlbum(c: Context, batch: List<Pair<LocalItem, String>>, onProgress: (Int, Float) -> Unit, chatId: Long, topicId: Int) {
        val need = batch.filter { Db.originalByHash(chatId, it.second) == null && Db.anyByHash(it.second)?.folder != ORIGINALS_FOLDER }
        if (need.isEmpty()) return
        for (chunk in need.chunked(10)) {
            val thumbs = chunk.map { thumbFor(c, it.first) }
            try {
                if (chunk.size == 1) {
                    val (i, h) = chunk.first()
                    uploadFile(i.path, i.size, "", thumbs[0], { onProgress(0, it) }, i.mime, c.cacheDir, forceDocument = true, meta = metaOf(i, h, original = true), chatId = chatId, topicId = topicId)
                    continue
                }
                val contents = chunk.mapIndexed { idx, (i, _) -> buildContent(SendKind.DOCUMENT, i.path, "", thumbs[idx]) }
                val metas = chunk.map { (i, h) -> metaOf(i, h, original = true) }
                val started = try { startAlbum(contents, chatId, topicId) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { null }
                if (started == null) {
                    chunk.forEachIndexed { idx, (i, h) ->
                        uploadFile(i.path, i.size, "", thumbs[idx], { onProgress(idx, it) }, i.mime, c.cacheDir, forceDocument = true, meta = metaOf(i, h, original = true), chatId = chatId, topicId = topicId)
                    }
                } else awaitAlbum(started, onProgress, metas, chatId)
            } finally { thumbs.forEach { it?.delete() } }
        }
    }

    /** Mantido pra fotos que já estavam na nuvem sem o arquivo original. */
    suspend fun uploadOriginalIfNeeded(c: Context, i: LocalItem, hash: String, mediaMsg: TdApi.Message, onProgress: (Float) -> Unit) {
        if (!Prefs.originalPhotos) return
        if (mediaMsg.content !is TdApi.MessagePhoto) return
        val chat = mediaMsg.chatId
        if (Db.originalByHash(chat, hash) != null) return
        uploadOriginalAlbum(c, listOf(i to hash), { _, p -> onProgress(p) }, chat, (mediaMsg.topicId as? TdApi.MessageTopicForum)?.forumTopicId ?: 0)
    }

    /** Envio genérico. Se a corrotina for cancelada (botão Parar), cancela o envio no TDLib e apaga a mensagem pendente. */
    suspend fun uploadFile(
        path: String,
        size: Long,
        caption: String,
        thumb: File?,
        onProgress: (Float) -> Unit,
        mime: String = "",
        cacheDir: File? = null,
        replyTo: Long = 0L,
        forceDocument: Boolean = false,
        meta: Meta? = null,
        chatId: Long = Prefs.chatId,
        topicId: Int = 0,
    ): TdApi.Message {
        val resolved = mime.ifBlank { Meta.mimeFromName(path) }
        val kind = if (forceDocument) SendKind.DOCUMENT else Meta.sendKind(resolved, size)
        var generated: File? = null
        var staged: File? = null
        // Arquivo sumiu (apagado, movido ou foi pra lixeira do celular): não adianta insistir.
        if (!File(path).isFile) throw TdException(404, GONE)
        try {
            val useThumb = thumb ?: if (kind == SendKind.VIDEO) {
                generated = videoThumb(path, cacheDir ?: Td.cacheDir())
                generated
            } else null
            return try {
                sendContent(buildContent(kind, path, caption, useThumb), onProgress, replyTo, meta, chatId, topicId)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) {
                // O Telegram não resolve o caminho de alguns arquivos ("Can't find real file path"):
                // sobe uma cópia temporária do mesmo arquivo.
                if ((e.message ?: "").contains("real file path", true) && File(path).isFile) {
                    DiagLog.log("BACKUP", "Telegram não achou o caminho; subindo cópia temporária de ${File(path).name}")
                    staged = stageCopy(path, cacheDir ?: Td.cacheDir())
                    return sendContent(buildContent(kind, staged.absolutePath, caption, useThumb), onProgress, replyTo, meta, chatId, topicId)
                }
                // Foto/vídeo com erro (ex.: IMAGE_PROCESS_FAILED) não vai como documento aqui.
                // O backup adia o item e tenta JPEG + documento no fim da fila.
                throw e
            }
        } finally { generated?.delete(); staged?.delete() }
    }

    const val GONE = "O arquivo não está mais no celular (apagado, movido ou na lixeira)"

    /** Cópia temporária de um arquivo local (quando o Telegram não aceita o caminho original). */
    private fun stageCopy(path: String, dir: File): File {
        val d = File(dir, "stage").apply { mkdirs() }
        val out = File(d, System.currentTimeMillis().toString() + "_" + File(path).name)
        File(path).inputStream().use { i -> out.outputStream().use { i.copyTo(it, 256 * 1024) } }
        return out
    }

    private fun buildContent(kind: SendKind, path: String, caption: String, thumb: File?): TdApi.InputMessageContent {
        val cap = TdApi.FormattedText(caption, emptyArray())
        val th = inputThumb(thumb)
        return when (kind) {
            SendKind.PHOTO -> TdApi.InputMessagePhoto().apply {
                val (w, h) = imageSize(path)
                photo = TdApi.InputPhoto().apply {
                    photo = TdApi.InputFileLocal(path)
                    thumbnail = th
                    width = w; height = h
                }
                this.caption = cap
            }
            SendKind.VIDEO -> TdApi.InputMessageVideo().apply {
                val (dur, w, h) = videoInfo(path)
                video = TdApi.InputVideo().apply {
                    video = TdApi.InputFileLocal(path)
                    thumbnail = th
                    duration = dur; width = w; height = h
                    supportsStreaming = true
                }
                this.caption = cap
            }
            SendKind.DOCUMENT -> TdApi.InputMessageDocument().apply {
                document = TdApi.InputDocument().apply {
                    document = TdApi.InputFileLocal(path)
                    thumbnail = th
                    disableContentTypeDetection = true
                }
                this.caption = cap
            }
        }
    }

    private fun sendOpts() = TdApi.MessageSendOptions().apply { disableNotification = true }

    private suspend fun startAlbum(contents: List<TdApi.InputMessageContent>, chatId: Long = Prefs.chatId, topicId: Int = 0): Array<TdApi.Message> {
        val sent = Td.send(TdApi.SendMessageAlbum().apply {
            this.chatId = chatId; this.topicId = Topics.topic(topicId)
            inputMessageContents = contents.toTypedArray(); options = sendOpts()
        }, 90_000)
        val tmps = sent.messages
        if (tmps.isNullOrEmpty()) throw TdException(0, "Álbum vazio")
        return tmps
    }

    /** Depois de um timeout no SendMessageAlbum, tenta achar o lote já enviado (sem reenviar). */
    private suspend fun recoverAlbum(chatId: Long, topicId: Int, metas: List<Meta>): List<TdApi.Message>? {
        kotlinx.coroutines.delay(1_500)
        val r = try {
            if (topicId != 0) Td.send(TdApi.GetForumTopicHistory(chatId, topicId, 0, 0, 40), 20_000)
            else Td.send(TdApi.GetChatHistory().apply { this.chatId = chatId; fromMessageId = 0; offset = 0; limit = 40; onlyLocal = false }, 20_000)
        } catch (_: Exception) { return null }
        val cutoff = (System.currentTimeMillis() / 1000L - 180).toInt()
        val media = (r.messages ?: emptyArray()).filter { m ->
            m.date >= cutoff && remoteOf(m) != null && !isIndexMessage(m)
        }.sortedBy { it.id }
        if (media.size < metas.size) return null
        val slice = media.takeLast(metas.size)
        slice.zip(metas).forEach { (msg, meta) -> remember(msg, meta) }
        return slice
    }

    private suspend fun awaitAlbum(tmps: Array<TdApi.Message>, onProgress: (Int, Float) -> Unit, metas: List<Meta>? = null, chatId: Long = Prefs.chatId): List<TdApi.Message> {
        val chat = chatId
        val out = ArrayList<TdApi.Message>(tmps.size)
        try {
            for (tmp in tmps) {
                val fileId = fileOf(tmp)?.id ?: -1
                val res = try { awaitSendOrStall(tmp.id, fileId) { p -> onProgress(out.size, p) } }
                catch (e: kotlinx.coroutines.CancellationException) {
                    withContext(kotlinx.coroutines.NonCancellable) {
                        tmps.forEach { cancelSending(chat, it.id, fileOf(it)?.id ?: -1) }
                    }
                    throw e
                }
                catch (e: TdException) {
                    if (e.code == 408) withContext(kotlinx.coroutines.NonCancellable) {
                        tmps.drop(out.size).forEach { cancelSending(chat, it.id, fileOf(it)?.id ?: -1) }
                    }
                    throw e
                }
                val msg = res.message ?: throw TdException(res.error?.code ?: 0, res.error?.message ?: "Falha no envio do álbum")
                val r = remoteOf(msg) ?: throw TdException(0, "Mensagem sem mídia")
                if (!r.file.remote.isUploadingCompleted) throw TdException(0, "Upload incompleto")
                val meta = metas?.getOrNull(out.size)
                if (meta != null) remember(msg, meta) else toCloud(msg)?.let { Db.putCloud(it); Db.bump() }
                out += msg
            }
            return out
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
    }

    private suspend fun sendContent(content: TdApi.InputMessageContent, onProgress: (Float) -> Unit, replyTo: Long = 0L, meta: Meta? = null, chatId: Long = Prefs.chatId, topicId: Int = 0): TdApi.Message {
        val chat = chatId
        var last: Exception? = null
        for (attempt in 0 until StallPolicy.MAX_TRIES) {
            val tmp = Td.send(TdApi.SendMessage().apply {
                this.chatId = chat; this.topicId = Topics.topic(topicId)
                inputMessageContent = content; options = sendOpts()
                if (replyTo != 0L) this.replyTo = TdApi.InputMessageReplyToMessage().apply { messageId = replyTo }
            }, 90_000)
            val fileId = fileOf(tmp)?.id ?: -1
            try {
                val res = try { awaitSendOrStall(tmp.id, fileId, onProgress) }
                catch (e: kotlinx.coroutines.CancellationException) {
                    withContext(kotlinx.coroutines.NonCancellable) { cancelSending(chat, tmp.id, fileId) }
                    throw e
                } catch (e: TdException) {
                    if (e.code == 408) withContext(kotlinx.coroutines.NonCancellable) { cancelSending(chat, tmp.id, fileId) }
                    throw e
                }
                val msg = res.message ?: throw TdException(res.error?.code ?: 0, res.error?.message ?: "Falha no envio")
                val r = remoteOf(msg) ?: throw TdException(0, "Mensagem sem mídia")
                if (!r.file.remote.isUploadingCompleted) throw TdException(0, "Upload incompleto")
                if (meta != null) remember(msg, meta) else toCloud(msg)?.let { Db.putCloud(it); Db.bump() }
                return msg
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                if (isCancel(e) || Prefs2.backupPaused) throw e
                last = e
                if (!StallPolicy.shouldRetry(attempt)) break
                delay(StallPolicy.backoffMs(attempt))
            }
        }
        throw last ?: TdException(0, "Falha no envio")
    }

    /** Espera o envio, mas aborta se o upload ficar parado sem progresso. */
    private suspend fun awaitSendOrStall(tmpId: Long, fileId: Int, onProgress: (Float) -> Unit): br.geracaoai.nuvem.tg.SendResult = coroutineScope {
        var lastAt = System.currentTimeMillis()
        var lastBytes = -1L
        val send = async { Td.awaitSend(tmpId) }
        val watch = launch {
            if (fileId > 0) launch {
                Td.fileUpdates.collect { f ->
                    if (f.id == fileId) {
                        val up = f.remote.uploadedSize.toLong()
                        if (up != lastBytes) { lastBytes = up; lastAt = System.currentTimeMillis() }
                        if (f.expectedSize > 0) onProgress(f.remote.uploadedSize.toFloat() / f.expectedSize)
                    }
                }
            }
            while (isActive && send.isActive) {
                delay(5_000)
                if (StallPolicy.stalled(lastAt, System.currentTimeMillis())) {
                    send.cancel()
                    break
                }
            }
        }
        try {
            send.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (Prefs2.backupPaused) throw e
            if (StallPolicy.stalled(lastAt, System.currentTimeMillis())) {
                throw TdException(408, "Envio parado (sem progresso). Tentando de novo.")
            }
            throw e
        } finally { watch.cancel() }
    }

    /** Apagar a mensagem pendente faz o TDLib abortar o upload; depois libera o arquivo parcial. */
    suspend fun cancelSending(chat: Long, tmpMsgId: Long, fileId: Int) {
        try { Td.send(TdApi.DeleteMessages(chat, longArrayOf(tmpMsgId), true)) } catch (_: Exception) {}
        if (fileId > 0) {
            try { Td.send(TdApi.CancelPreliminaryUploadFile(fileId)) } catch (_: Exception) {}
            try { Td.send(TdApi.CancelDownloadFile(fileId, false)) } catch (_: Exception) {}
        }
    }

    // ---------- Liberar espaço ----------
    /** Estimativa rápida (usa hashes em cache): itens locais cujo hash+tamanho já estão na nuvem. */
    fun freeableQuick(c: Context): Freeable {
        if (Prefs.destChats().isEmpty()) return Freeable(emptyList(), 0)
        val media = LocalMedia.all(c)
        // Arquivos das pastas do modo Arquivos (PDF, ZIP, áudio…) que já subiram.
        val files = try { FileScan.keys().flatMap { FileScan.walk(it) } } catch (_: Exception) { emptyList() }
        val seen = HashSet<String>()
        val items = (media + files).filter { i ->
            if (!seen.add(i.path)) return@filter false
            val h = Db.cachedHash(i.path, i.size, i.mtime) ?: return@filter false
            Db.anyByHash(h, i.size) != null
        }
        return Freeable(items, items.sumOf { it.size })
    }

    fun freeableOlderThan(c: Context, days: Int): Freeable {
        if (days <= 0) return Freeable(emptyList(), 0)
        val cutoff = System.currentTimeMillis() - days * 86400000L
        val all = freeableQuick(c)
        val items = all.items.filter { it.taken in 1 until cutoff || (it.taken <= 0 && it.mtime in 1 until cutoff) }
        return Freeable(items, items.sumOf { it.size })
    }

    /** Itens da pasta pra tela de Liberar: locais (salvos ou não) + só na nuvem. Só lê o banco local. */
    fun folderMedia(c: Context, bucket: String): List<FolderMediaItem> {
        // Modo tudo: pasta sem nome (bucket "") não existe no MediaStore como filtro; usa a varredura completa.
        val local = if (Prefs.backupAll) MediaScan.allAnywhere(c).filter { it.bucket == bucket }
            .sortedWith(compareBy<LocalItem> { it.taken }.thenBy { it.mediaId })
            else LocalMedia.inBucket(c, bucket)
        val cloud = Db.allCloudMany(Prefs.galleryChats()).filter { it.folder == bucket }
        return FolderMedia.merge(local, cloud) { i -> Db.cachedHash(i.path, i.size, i.mtime) }
    }

    /** Verificação rigorosa antes de apagar: confere na hora se a mensagem ainda existe no Telegram. */
    suspend fun verifyForDelete(items: List<LocalItem>, onProgress: (Int) -> Unit): List<LocalItem> = withContext(Dispatchers.IO) {
        // 1) sem rede: acha no banco a mensagem de cada arquivo (hash e tamanho)
        val cands = ArrayList<Triple<LocalItem, CloudItem, String>>()
        for (i in items) {
            try {
                val f = File(i.path); if (!f.exists() || f.length() != i.size) continue
                val h = Db.cachedHash(i.path, i.size, i.mtime) ?: Hash.quick(f)
                val ci = Db.anyByHash(h, i.size) ?: Db.anyByHash(h) ?: Db.anyByNameSize(i.name, i.size) ?: continue
                cands += Triple(i, ci, h)
            } catch (_: Exception) {}
        }
        // 2) rede: uma consulta por 100 mensagens (antes: uma por arquivo, com até 20 s de espera cada)
        val out = ArrayList<LocalItem>()
        var done = 0
        for ((chat, group) in cands.groupBy { it.second.chatId }) {
            for (chunk in group.chunked(100)) {
                val byId: Map<Long, TdApi.Message> = try {
                    val r = Td.send(TdApi.GetMessages(chat, chunk.map { it.second.msgId }.toLongArray()), 30_000)
                    (r.messages ?: emptyArray()).filterNotNull().associateBy { it.id }
                } catch (_: Exception) { emptyMap() }
                for ((item, ci, h) in chunk) {
                    val m = byId[ci.msgId] ?: continue
                    if (matchesOnTelegram(m, h, item.size, ci.size)) out += item
                }
                done += chunk.size
                onProgress(done)
            }
        }
        out
    }

    /** A mensagem no Telegram é o mesmo arquivo (hash/tamanho na legenda) e o upload terminou. */
    private fun matchesOnTelegram(m: TdApi.Message, h: String, size: Long, cloudSize: Long): Boolean {
        val r = remoteOf(m) ?: return false
        val meta = Meta.parse(captionOf(m))
        val match = when {
            meta != null -> (meta.hash == h || meta.hash.isBlank()) && (meta.size == size || meta.size == 0L)
            cloudSize == size -> true
            else -> false
        }
        return match && r.file.remote.isUploadingCompleted && (r.file.remote.id.isNotEmpty() || r.file.remote.uniqueId.isNotEmpty())
    }

    /**
     * Confere no Telegram quais mensagens do índice ainda existem.
     * O que foi apagado (ou histórico limpo) sai do banco local: some da galeria,
     * o "Liberar espaço" não conta, e o próximo backup reenvia se ainda estiver no celular.
     */
    suspend fun reconcileCloud(force: Boolean = false, onProgress: ((Int, Int) -> Unit)? = null): Int = withContext(Dispatchers.IO) {
        reconcileLock.withLock {
            if (!force && lastReconcileAt != 0L && System.currentTimeMillis() - lastReconcileAt < 30 * 60_000L) return@withLock 0
            if (Prefs.allKnownChats().isEmpty()) { lastReconcileAt = System.currentTimeMillis(); return@withLock 0 }
            var removed = 0
            // o Telegram precisa CONHECER a conversa antes (senão responde "Chat not found" e parecia que tudo tinha sumido)
            runCatching { loadChatList() }
            runCatching { Localizador.mensagensSalvas() }
            for (chat in Prefs.allKnownChats()) {
                val stored = Db.idsForChat(chat)
                if (stored.isEmpty()) continue
                if (runCatching { Td.send(TdApi.GetChat(chat), 20_000) }.isFailure) {
                    DiagLog.log("CONFERIR", "conversa $chat não abriu agora: nada dela é apagado da galeria")
                    continue
                }
                val found = HashSet<Long>()
                val unknown = HashSet<Long>()
                var goneChat = false
                for (chunk in stored.chunked(100)) {
                    var tries = 0
                    while (tries < 5) {
                        try {
                            val r = Td.send(TdApi.GetMessages(chat, chunk.toLongArray()), 20_000)
                            found += CloudSync.foundIds((r.messages ?: emptyArray()).map { it?.id })
                            onProgress?.invoke(found.size + removed, stored.size)
                            break
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: TdException) {
                            if (CloudSync.isChatGone(e.code, e.message)) { goneChat = true; break }
                            val sec = floodWaitSeconds(e.message) ?: if (e.code == 429) 5 else null
                            if (sec != null && sec > 90) { unknown += chunk; break }
                            if (sec != null) { delay((sec + 1) * 1000L); tries++ }
                            else {
                                // não deu pra ler o lote agora: fica no índice (não é tratado como apagado)
                                unknown += chunk
                                break
                            }
                        }
                    }
                    if (goneChat) break
                }
                if (goneChat) {
                    // antes apagava da galeria TUDO da conversa (e o backup mandava tudo de novo); agora não mexe
                    DiagLog.log("CONFERIR", "Telegram não achou a conversa $chat agora: nada apagado")
                } else {
                    val missing = CloudSync.missingIds(stored, found + unknown)
                    if (missing.isNotEmpty()) {
                        // não está mais nesse lugar: procura nas Mensagens Salvas, no grupo e nos outros antes de esquecer
                        val esquecer = ArrayList<Long>()
                        for (id in missing) {
                            val ci = Db.getCloud(chat, id) ?: continue
                            val onde = runCatching { Localizador.achar(ci) }.getOrNull()
                            if (onde != null && !Db.hasMsg(onde.first, onde.second)) {
                                Db.transaction { Db.deleteCloud(chat, id); Db.putCloud(ci.copy(chatId = onde.first, msgId = onde.second)) }
                            } else if (onde != null) esquecer += id   // já tem a linha certa lá
                            else if (Localizador.leuTudo()) esquecer += id
                            // leitura incompleta: fica como está (não some da galeria por engano)
                        }
                        if (esquecer.isNotEmpty()) {
                            DiagLog.log("CONFERIR", "${esquecer.size} itens não existem mais em lugar nenhum do Telegram (chat $chat)")
                            Db.forgetMessages(chat, esquecer)
                            removed += esquecer.size
                        }
                    }
                }
            }
            lastReconcileAt = System.currentTimeMillis()
            if (removed > 0) Db.bump()
            removed
        }
    }

    // ---------- Arquivos da nuvem ----------
    suspend fun message(ci: CloudItem): TdApi.Message = Localizador.mensagem(ci) { c, m -> mensagemEm(c, m) }

    private suspend fun mensagemEm(chat: Long, msg: Long): TdApi.Message = try {
        Td.send(TdApi.GetMessage(chat, msg))
    } catch (e: TdException) {
        // logo depois de abrir o app o Telegram pode ainda não conhecer a conversa ("Chat not found"): carrega e tenta de novo
        if (!(e.message ?: "").contains("chat not found", true)) throw e
        runCatching { Td.send(TdApi.LoadChats(TdApi.ChatListMain(), 200), 20_000) }
        runCatching { Td.send(TdApi.LoadChats(TdApi.ChatListArchive(), 200), 20_000) }
        runCatching { Td.send(TdApi.GetChat(chat), 20_000) }
        Td.send(TdApi.GetMessage(chat, msg))
    }

    /** Quantos itens da galeria não foram achados no endereço salvo (a tela dispara a relocalização). */
    val sumidos = kotlinx.coroutines.flow.MutableStateFlow(0)

    /**
     * Resolve o arquivo atual no TDLib (o file id muda a cada sessão).
     * Usa GetMessage, e se falhar tenta o remote id / uniqueId.
     * Já dispara o download do começo, com prioridade alta, pra o player começar rápido.
     */
    suspend fun playable(ci: CloudItem): Playable = withContext(Dispatchers.IO) {
        val orig = originalItem(ci)?.takeIf {
            it.mime.startsWith("video/") || it.mime.contains("mp4") || it.mime.contains("quicktime")
        }
        val candidates = listOfNotNull(orig, ci).distinctBy { it.msgId to it.chatId }
        var lastErr: Exception? = null
        var file: TdApi.File? = null
        var mime = ci.mime.ifBlank { "video/mp4" }
        var name = ci.name
        var unique = ci.uniqueId
        var remoteId = ""
        for (src in candidates) {
            try {
                val msg = message(src)
                val rf = remoteOf(msg) ?: continue
                file = rf.file
                mime = rf.mime.ifBlank { mime }
                name = rf.name.ifBlank { name }
                unique = rf.uniqueId.ifBlank { unique }
                remoteId = rf.file.remote?.id ?: remoteId
                if (file != null && file.id > 0) break
            } catch (e: Exception) { lastErr = e }
        }
        if (file == null || file.id <= 0) {
            val ids = listOf(remoteId, unique, ci.uniqueId).filter { it.isNotBlank() }.distinct()
            val types = listOf(TdApi.FileTypeVideo(), TdApi.FileTypeDocument(), TdApi.FileTypeAnimation(), TdApi.FileTypeNone())
            loop@ for (id in ids) for (tp in types) {
                try {
                    val f = Td.send(TdApi.GetRemoteFile(id, tp), 15_000)
                    if (f != null && f.id > 0) { file = f; break@loop }
                } catch (e: Exception) { lastErr = e }
            }
        }
        val opened = file ?: throw TdException((lastErr as? TdException)?.code ?: 404,
            lastErr?.message ?: "Não achei este vídeo no Telegram. Ele pode ter sido apagado.")
        var fresh = try { Td.send(TdApi.GetFile(opened.id), 15_000) } catch (_: Exception) { opened }
        // Marcado como baixado mas o arquivo sumiu (limpeza de cache): o player ficava esperando até desistir.
        if (fresh.local?.isDownloadingCompleted == true && !File(fresh.local.path).exists()) {
            runCatching { Td.send(TdApi.DeleteFile(fresh.id), 10_000) }
            fresh = try { Td.send(TdApi.GetFile(fresh.id), 15_000) } catch (_: Exception) { fresh }
        }
        if (fresh.id <= 0) throw TdException(400, "O Telegram não reconheceu o arquivo deste vídeo. Tente de novo.")
        br.geracaoai.nuvem.tg.TgStream.update(fresh)
        val size = PlaybackFile.resolvedSize(fresh.size, fresh.expectedSize, ci.size)
        try {
            val started = Td.send(TdApi.DownloadFile(fresh.id, 32, 0, 0, false), 20_000)
            br.geracaoai.nuvem.tg.TgStream.update(started)
            val loc = started.local
            val path = loc?.path ?: fresh.local?.path ?: ""
            val done = loc?.isDownloadingCompleted == true
            return@withContext Playable(started.id, PlaybackFile.resolvedSize(started.size, started.expectedSize, size),
                mime, name, started.remote?.uniqueId ?: unique, started.remote?.id ?: remoteId, path, done)
        } catch (e: TdException) {
            // file id inválido nesta sessão: última tentativa pelo remote id
            if ("FILE_ID" in (e.message ?: "").uppercase() || e.code == 400) {
                val rid = fresh.remote?.id?.ifBlank { remoteId } ?: remoteId
                if (rid.isNotBlank()) {
                    val f2 = Td.send(TdApi.GetRemoteFile(rid, TdApi.FileTypeVideo()), 15_000)
                    Td.send(TdApi.DownloadFile(f2.id, 32, 0, 0, false), 20_000)
                    br.geracaoai.nuvem.tg.TgStream.update(f2)
                    val sz = PlaybackFile.resolvedSize(f2.size, f2.expectedSize, size)
                    return@withContext Playable(f2.id, sz, mime, name, f2.remote?.uniqueId ?: unique, f2.remote?.id ?: rid, f2.local?.path ?: "", f2.local?.isDownloadingCompleted == true)
                }
            }
            throw TdException(e.code, "Não deu pra começar o download: ${e.message ?: "erro"}")
        }
    }

    /** No máximo 4 miniaturas pedidas ao Telegram ao mesmo tempo (antes: uma por quadradinho da grade, muitas desistiam). */
    private val thumbGate = kotlinx.coroutines.sync.Semaphore(6)

    /** Miniatura guardada de vez no app (não some ao fechar nem no Limpar cache). */
    fun thumbDisk(ci: CloudItem) = File(File(Td.filesDir(), "thumbs"), "${ci.chatId}_${ci.msgId}.jpg")

    /** Miniaturas feitas no próprio celular (arquivo original ainda aqui): rápidas, sem internet. */
    private val localGate = kotlinx.coroutines.sync.Semaphore(3)

    /**
     * Miniatura de um item da nuvem, nesta ordem:
     * 1) a já guardada no app; 2) feita do arquivo original, se ainda está no celular;
     * 3) a miniatura do Telegram; 4) foto sem miniatura no Telegram (backup como arquivo): baixa a foto
     * (até 25 MB) e reduz. Devolve null só quando não há como (ex.: vídeo sem miniatura e fora do celular).
     */
    private var thumbErros = 0
    private fun thumbFalhou(motivo: String?, ci: CloudItem) {
        if (thumbErros++ < 30) DiagLog.log("MINIATURA", "não carregou ${ci.name} (${ci.chatId}/${ci.msgId}): ${motivo ?: "?"}")
    }

    suspend fun thumbPath(ci: CloudItem): String? = withContext(Dispatchers.IO) {
        val disk = thumbDisk(ci)
        if (disk.length() > 0) return@withContext disk.path
        if (ci.path.isNotBlank() && File(ci.path).isFile) {
            localGate.withPermit { if (salvarMiniatura(File(ci.path), ci.isVideo || isVideoName(ci.name), disk)) return@withContext disk.path }
        }
        thumbGate.withPermit {
            try {
                val msg = try { message(ci) } catch (e: TdException) {
                    // a mensagem não existe mais no Telegram (apagada/movida): tira da galeria em vez de ficar um quadrado vazio
                    if (e.code == 404) { sumidos.value++; thumbFalhou("não está mais nesse lugar do Telegram", ci) }
                    else thumbFalhou(e.message, ci)
                    return@withPermit null
                }
                if (Db.mini(ci.chatId, ci.msgId) == null) remoteOf(msg)?.mini?.let { m -> runCatching { Db.getCloud(ci.chatId, ci.msgId)?.let { Db.putCloud(it.copy(mini = m)) } } }
                val t = thumbFileOf(msg)
                if (t != null) {
                    var p = Td.send(TdApi.DownloadFile(t.id, Uso.PRIO_MINIATURA, 0, 0, true), 60_000).local.path
                    // O Telegram acha que já baixou, mas o arquivo sumiu (ex.: limpeza de cache): esquece e baixa de novo.
                    if (p.isBlank() || !File(p).exists()) {
                        runCatching { Td.send(TdApi.DeleteFile(t.id), 10_000) }
                        p = Td.send(TdApi.DownloadFile(t.id, Uso.PRIO_MINIATURA, 0, 0, true), 60_000).local.path
                    }
                    if (p.isNotBlank() && File(p).exists()) {
                        disk.parentFile?.mkdirs(); File(p).copyTo(disk, overwrite = true); return@withPermit disk.path
                    }
                }
                // Sem miniatura no Telegram: se é foto, baixa ela mesma (pequena) e faz a miniatura.
                val f = fileOf(msg)
                val ehFoto = ci.mime.startsWith("image/") || isImageName(ci.name) || msg.content is TdApi.MessagePhoto
                if (f != null && ehFoto && (f.size in 1..25L * 1024 * 1024 || f.expectedSize in 1..25L * 1024 * 1024)) {
                    val p = try { Td.send(TdApi.DownloadFile(f.id, Uso.PRIO_VIZINHA, 0, 0, true), 120_000).local.path }
                        catch (e: kotlinx.coroutines.CancellationException) {
                            // saiu da tela: para de baixar a foto inteira, libera a internet pras outras
                            fundoScope.launch { runCatching { Td.send(TdApi.CancelDownloadFile(f.id, false), 5_000) } }
                            throw e
                        }
                    if (p.isNotBlank() && File(p).exists() && salvarMiniatura(File(p), false, disk)) return@withPermit disk.path
                }
                null
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { thumbFalhou(e.message, ci); null }
        }
    }

    private fun isImageName(n: String) = n.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "dng")
    private fun isVideoName(n: String) = n.substringAfterLast('.', "").lowercase() in setOf("mp4", "mkv", "mov", "3gp", "webm", "avi", "m4v")

    /** Faz uma miniatura de ~320px do arquivo e guarda em [out]. */
    private fun salvarMiniatura(src: File, video: Boolean, out: File): Boolean = try {
        val sz = Size(320, 320)
        val bmp: Bitmap? = if (video) runCatching { android.media.ThumbnailUtils.createVideoThumbnail(src, sz, null) }.getOrNull()
            else runCatching { android.media.ThumbnailUtils.createImageThumbnail(src, sz, null) }.getOrNull()
                ?: runCatching { BitmapFactory.decodeFile(src.path, BitmapFactory.Options().apply { inSampleSize = 8 }) }.getOrNull()
        if (bmp == null) false else {
            out.parentFile?.mkdirs()
            val tmp = File(out.path + ".tmp")
            FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.JPEG, 82, it) }
            bmp.recycle()
            tmp.renameTo(out) && out.length() > 0
        }
    } catch (_: Throwable) { false }

    fun originalItem(ci: CloudItem): CloudItem? = if (ci.hash.isBlank()) null else Db.originalByHash(ci.chatId, ci.hash)

    /**
     * Foto pra ver na tela, o mais rápido possível: o arquivo ainda no celular; senão a foto do próprio
     * item (a versão de tela do Telegram, leve), com prioridade máxima; o original pesado só se não houver outra.
     */
    suspend fun viewPath(ci: CloudItem, onProgress: ((Int) -> Unit)? = null): String? = withContext(Dispatchers.IO) {
        if (ci.path.isNotBlank() && File(ci.path).let { it.isFile && it.canRead() }) return@withContext ci.path
        listOfNotNull(ci, originalItem(ci)).forEach { item ->
            var fid = 0
            try {
                val f = fileOf(message(item)) ?: return@forEach
                fid = f.id
                f.local?.path?.takeIf { f.local.isDownloadingCompleted && File(it).exists() }?.let { return@withContext it }
                // pede na frente de tudo e acompanha a porcentagem
                Td.send(TdApi.DownloadFile(f.id, Uso.PRIO_VER, 0, 0, false), 20_000)
                val fim = System.currentTimeMillis() + 180_000
                var parado = 0
                var antes = -1L
                while (System.currentTimeMillis() < fim) {
                    val g = Td.send(TdApi.GetFile(f.id), 15_000)
                    val loc = g.local
                    if (loc != null && loc.isDownloadingCompleted && loc.path.isNotBlank() && File(loc.path).exists()) return@withContext loc.path
                    val tam = maxOf(g.size, g.expectedSize, item.size, 1L)
                    val got = loc?.downloadedSize ?: 0L
                    onProgress?.invoke(((got * 100) / tam).toInt().coerceIn(0, 99))
                    if (got == antes) parado++ else { parado = 0; antes = got }
                    // travou (ex.: Telegram reconectando): pede de novo
                    if (loc?.isDownloadingActive != true || parado > 40) {
                        parado = 0
                        runCatching { Td.send(TdApi.DownloadFile(f.id, Uso.PRIO_VER, 0, 0, false), 15_000) }
                    }
                    delay(200)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // fechou a foto antes de terminar: não deixa ela ocupando a internet
                if (fid != 0) fundoScope.launch { runCatching { Td.send(TdApi.CancelDownloadFile(fid, false), 5_000) } }
                throw e
            } catch (_: Exception) {}
        }
        null
    }

    /** Já começa a baixar as fotos vizinhas (deslizar pro lado abre na hora). */
    suspend fun prefetchView(ci: CloudItem) = withContext(Dispatchers.IO) {
        if (ci.isVideo || (ci.path.isNotBlank() && File(ci.path).isFile)) return@withContext
        try { fileOf(message(ci))?.let { if (it.local?.isDownloadingCompleted != true) Td.send(TdApi.DownloadFile(it.id, Uso.PRIO_VIZINHA, 0, 0, false), 15_000) } } catch (_: Exception) {}
    }

    suspend fun fullPath(ci: CloudItem): String? {
        val src = originalItem(ci) ?: ci
        val f = fileOf(message(src)) ?: return null
        return Td.send(TdApi.DownloadFile(f.id, 32, 0, 0, true), 0).local.path.ifBlank { null }
    }

    /** Uma vez: apaga da nuvem os ícones/logos que já subiram. Só mexe se o arquivo original ainda está no aparelho. */
    suspend fun purgeIconsOnce(c: Context): Int = withContext(Dispatchers.IO) {
        // DESLIGADO: não apaga nada da nuvem sozinho
        if (true) return@withContext 0
        if (Prefs2.iconsPurged || !Td.ready || Prefs.chatId == 0L) return@withContext 0
        val junk = Db.allCloudMany(Prefs.allKnownChats()).filter { ci ->
            File(ci.path).isFile && MediaScan.isIconFile(ci.path, ci.name, ci.size, ci.mime)
        }
        var n = 0
        for ((chat, items) in junk.groupBy { it.chatId }) for (chunk in items.chunked(100)) {
            try { Td.send(TdApi.DeleteMessages(chat, chunk.map { it.msgId }.toLongArray(), true), 30_000) } catch (_: Exception) { continue }
            chunk.forEach { Db.deleteCloud(chat, it.msgId) }
            n += chunk.size
        }
        Prefs2.iconsPurged = true
        if (n > 0) ActionLog.add("ícones", "Apaguei $n ícones e logos da nuvem", n, 0)
        n
    }

    suspend fun deleteFromCloud(ci: CloudItem) {
        val orig = originalItem(ci)
        val ids = if (orig != null) longArrayOf(ci.msgId, orig.msgId) else longArrayOf(ci.msgId)
        Td.send(TdApi.DeleteMessages(ci.chatId, ids, true))
        Db.deleteCloud(ci.chatId, ci.msgId)
        if (orig != null) Db.deleteCloud(orig.chatId, orig.msgId)
    }

    fun restoreRelativePath(ci: CloudItem): String = RestoreLogic.pastaRestaurar(ci.folder)

    /** Baixa o arquivo completo do Telegram (com espera de verdade) e devolve o caminho local. */
    suspend fun downloadOriginal(ci: CloudItem, onProgress: ((Float) -> Unit)? = null, prioridade: Int = Uso.PRIO_VER): String? = withContext(Dispatchers.IO) {
        // A mensagem pode ter mudado de lugar (Organizar, Putaria, limpeza de duplicadas): tenta todas as cópias conhecidas.
        val candidatos = listOfNotNull(
            originalItem(ci), ci, Db.getCloud(ci.chatId, ci.msgId),
            ci.hash.takeIf { it.isNotBlank() }?.let { Db.anyByHash(it) },
            Db.anyByNameSize(ci.name, ci.size),
        ).distinctBy { it.chatId to it.msgId }
        var src = ci
        var f0: TdApi.File? = null
        for (cand in candidatos) {
            val m = try { message(cand) } catch (_: Exception) { null } ?: continue
            val f = fileOf(m) ?: continue
            src = cand; f0 = f; break
        }
        if (f0 == null) {
            DiagLog.log("RESTAURAR", "${ci.name}: não achei a mensagem no Telegram (tentei ${candidatos.size} cópias) — pode ter sido apagada")
            ultimoErro[ci.chatId to ci.msgId] = "Não está mais no Telegram (foi apagado ou movido)"
            return@withContext null
        }
        var fid = f0.id
        try { Td.send(TdApi.DownloadFile(fid, prioridade, 0, 0, false), 20_000) } catch (_: Exception) {}
        val deadline = System.currentTimeMillis() + 30L * 60_000
        var lastErr: Exception? = null
        var ultimoBytes = -1L
        var semAndarDesde = System.currentTimeMillis()
        while (System.currentTimeMillis() < deadline) {
            if (br.geracaoai.nuvem.work.Restore.parando) {
                try { Td.send(TdApi.CancelDownloadFile(fid, false), 5_000) } catch (_: Exception) {}
                return@withContext null
            }
            try {
                val f = Td.send(TdApi.GetFile(fid), 15_000)
                val loc = f.local
                val path = loc?.path ?: ""
                val size = PlaybackFile.resolvedSize(f.size, f.expectedSize, src.size).coerceAtLeast(1L)
                val got = loc?.downloadedSize ?: 0
                onProgress?.invoke((got.toFloat() / size).coerceIn(0f, 1f))
                if (loc?.isDownloadingCompleted == true && path.isNotBlank() && File(path).isFile && File(path).length() > 0L) {
                    return@withContext path
                }
                if (got != ultimoBytes) { ultimoBytes = got; semAndarDesde = System.currentTimeMillis() }
                // parado há 45 s (e não é porque você está vendo algo): pega a mensagem de novo (o "passe" do arquivo vence) e recomeça
                if (!Uso.vendo && System.currentTimeMillis() - semAndarDesde > 45_000) {
                    DiagLog.log("RESTAURAR", "${ci.name}: download parado em ${got / 1024} KB, renovando")
                    runCatching { fileOf(message(src))?.let { fid = it.id } }
                    runCatching { Td.send(TdApi.CancelDownloadFile(fid, false), 5_000) }
                    semAndarDesde = System.currentTimeMillis()
                    try { Td.send(TdApi.DownloadFile(fid, prioridade, got.coerceAtLeast(0), 0, false), 15_000) } catch (e: Exception) { lastErr = e }
                } else if (loc?.isDownloadingActive != true) {
                    try { Td.send(TdApi.DownloadFile(fid, prioridade, got.coerceAtLeast(0), 0, false), 15_000) } catch (e: Exception) { lastErr = e }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { lastErr = e }
            delay(250)
        }
        DiagLog.log("RESTAURAR", "${ci.name}: download não terminou em 30 min", lastErr)
        ultimoErro[ci.chatId to ci.msgId] = "Download não terminou: ${lastErr?.message ?: "Telegram não mandou o arquivo"}"
        null
    }

    /** Restaura para a pasta original, se der; senão Pictures/Movies/Restaurados/álbum. */
    suspend fun restore(c: Context, ci: CloudItem, onProgress: ((Float) -> Unit)? = null): Boolean = withContext(Dispatchers.IO) {
        if (br.geracaoai.nuvem.work.Restore.parando) return@withContext false
        val src = downloadOriginal(ci, onProgress, 16) ?: return@withContext false   // você mandou restaurar: na frente das miniaturas
        val srcFile = File(src)
        if (!srcFile.isFile || srcFile.length() <= 0L) return@withContext false
        // o formato de verdade manda (não o nome/tipo que veio do Telegram)
        val cabeca = try { srcFile.inputStream().use { i -> ByteArray(512).let { b -> val n = i.read(b); if (n > 0) b.copyOf(n) else ByteArray(0) } } } catch (_: Exception) { ByteArray(0) }
        val real = RestoreLogic.tipoReal(cabeca)
        val video = real?.first?.startsWith("video/") ?: ci.isVideo
        val foto = real?.first?.startsWith("image/") ?: ci.mime.startsWith("image/")
        if (!video && !foto) return@withContext restoreFile(c, ci, srcFile)
        val mime = real?.first ?: ci.mime.ifBlank { if (video) "video/mp4" else "image/jpeg" }
        val ext = real?.second ?: if (video) "mp4" else "jpg"
        val nome = RestoreLogic.nomeComExtensao(ci.name.ifBlank { srcFile.name }, ext)
        if (real != null && (real.first != ci.mime || nome != ci.name)) DiagLog.log("RESTAURAR", "${ci.name}: era '${ci.mime}', na verdade é ${real.first} → salvo como $nome")
        val rels = listOf(RestoreLogic.pastaRestaurar(ci.folder), RestoreLogic.mediaRelativePath("", ci.folder, video))
        for (rel in rels.distinct()) {
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, nome)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
                if (ci.taken > 0) put(MediaStore.MediaColumns.DATE_TAKEN, ci.taken)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val coll = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            var uri: android.net.Uri? = null
            try {
                uri = c.contentResolver.insert(coll, cv) ?: continue
                c.contentResolver.openOutputStream(uri)!!.use { o -> srcFile.inputStream().use { it.copyTo(o, 256 * 1024) } }
                // tira do "pendente" (arquivo pendente fica escondido como .pending-… e o gerenciador não mostra)
                var liberado = false
                repeat(3) { if (!liberado) liberado = runCatching { c.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) > 0 }.getOrDefault(false) }
                val ondeFicou = conferirNoDisco(c, uri, srcFile.length())
                if (!liberado || ondeFicou == null) {
                    DiagLog.log("RESTAURAR", "${ci.name}: não ficou certo no disco (liberado=$liberado, caminho=$ondeFicou) — tentando de novo")
                    runCatching { c.contentResolver.delete(uri, null, null) }
                    continue
                }
                RestoreStore.markKeyDone(ci.chatId, ci.msgId)
                RestoreStore.anotarPasta(ondeFicou.substringBeforeLast('/').replace(Regex("^/storage/emulated/\\d+/"), ""))
                return@withContext true
            } catch (e: Exception) {
                DiagLog.log("RESTAURAR", "${ci.name}: falhou em $rel", e)
                if (uri != null) {
                    runCatching { c.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) }
                    runCatching { c.contentResolver.delete(uri, null, null) }
                }
            }
        }
        false
    }

    /** Confere que o arquivo restaurado existe de verdade no disco, inteiro e sem estar escondido. Devolve o caminho. */
    @Suppress("DEPRECATION")
    private fun conferirNoDisco(c: Context, uri: android.net.Uri, tamanho: Long): String? = try {
        c.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.IS_PENDING), null, null, null)?.use { cur ->
            if (!cur.moveToFirst()) null else {
                val caminho = cur.getString(0) ?: ""
                val pend = cur.getInt(2)
                val f = File(caminho)
                val nomeOk = !f.name.startsWith(".")
                val tamOk = !f.canRead() || f.length() == tamanho || cur.getLong(1) == tamanho
                if (caminho.isNotBlank() && pend == 0 && nomeOk && tamOk) caminho else null
            }
        }
    } catch (_: Exception) { null }

    /**
     * Confere TUDO que o app já restaurou: libera os que ficaram "pendentes" (escondidos),
     * corrige a extensão/formato errado e diz em que pastas os arquivos estão.
     */
    data class Conserto(val total: Int, val liberados: Int, val renomeados: Int, val apagadosVazios: Int, val pastas: List<Pair<String, Int>>)

    @Suppress("DEPRECATION")
    suspend fun consertarRestaurados(c: Context, aviso: (String) -> Unit = {}): Conserto = withContext(Dispatchers.IO) {
        val uriTodos = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.SIZE)
        val args = android.os.Bundle().apply {
            putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME}=?")
            putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(c.packageName))
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        var total = 0; var liberados = 0; var renomeados = 0; var vazios = 0
        val pastas = HashMap<String, Int>()
        c.contentResolver.query(uriTodos, cols, args, null)?.use { cur ->
            while (cur.moveToNext()) {
                total++
                if (total % 25 == 0) aviso("Conferindo… $total")
                val id = cur.getLong(0); val caminho = cur.getString(1) ?: ""; val nome = cur.getString(2) ?: ""
                val mime = cur.getString(3) ?: ""; val pend = cur.getInt(4); val rel = cur.getString(5) ?: ""; val tam = cur.getLong(6)
                val ehVideo = mime.startsWith("video/")
                val base = if (ehVideo) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    else if (mime.startsWith("image/")) MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else uriTodos
                val u = android.content.ContentUris.withAppendedId(base, id)
                if (pend == 1) {
                    if (tam <= 0L && File(caminho).length() <= 0L) { runCatching { c.contentResolver.delete(u, null, null) }; vazios++; continue }
                    if (runCatching { c.contentResolver.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) }.getOrDefault(0) > 0) liberados++
                }
                if (mime.startsWith("video/") || mime.startsWith("image/")) {
                    val cab = runCatching { c.contentResolver.openInputStream(u)?.use { i -> ByteArray(512).let { b -> val n = i.read(b); if (n > 0) b.copyOf(n) else ByteArray(0) } } }.getOrNull()
                    val real = cab?.let { RestoreLogic.tipoReal(it) }
                    if (real != null) {
                        val novo = RestoreLogic.nomeComExtensao(nome, real.second)
                        if (novo != nome || real.first != mime) {
                            val ok = runCatching { c.contentResolver.update(u, ContentValues().apply {
                                put(MediaStore.MediaColumns.DISPLAY_NAME, novo); put(MediaStore.MediaColumns.MIME_TYPE, real.first) }, null, null) }.getOrDefault(0) > 0
                            if (ok) { renomeados++; DiagLog.log("CONSERTO", "$nome → $novo (${real.first})") }
                        }
                    }
                }
                val pasta = rel.trimEnd('/').ifBlank { caminho.substringBeforeLast('/').replace(Regex("^/storage/emulated/\\d+/"), "") }
                pastas[pasta] = (pastas[pasta] ?: 0) + 1
            }
        }
        Conserto(total, liberados, renomeados, vazios, pastas.entries.sortedByDescending { it.value }.map { it.key to it.value })
    }

    /** Arquivo comum (PDF, ZIP, documento…): volta para o caminho original; se não der, Download/Nuvem/pasta. */
    private fun restoreFile(c: Context, ci: CloudItem, srcFile: File): Boolean {
        val name = ci.name.ifBlank { srcFile.name }
        if (AllFilesAccess.granted() && ci.path.contains('/')) {
            try {
                val root = LocalMedia.storageRoots().firstOrNull() ?: File("/storage/emulated/0")
                var target = File(root, ci.path.trimStart('/'))
                if (target.exists() && target.length() != ci.size) target = File(target.parentFile, "restaurado_" + target.name)
                if (target.exists() && target.length() == ci.size) { RestoreStore.markKeyDone(ci.chatId, ci.msgId); return true }
                target.parentFile?.mkdirs()
                srcFile.inputStream().use { i -> target.outputStream().use { i.copyTo(it) } }
                if (ci.taken > 0) target.setLastModified(ci.taken)
                RestoreStore.markKeyDone(ci.chatId, ci.msgId)
                return true
            } catch (_: Exception) {}
        }
        var uri: android.net.Uri? = null
        return try {
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, ci.mime.ifBlank { "application/octet-stream" })
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Nuvem/${ci.folder.ifBlank { "Arquivos" }}/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            uri = c.contentResolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv) ?: return false
            c.contentResolver.openOutputStream(uri)!!.use { o -> srcFile.inputStream().use { it.copyTo(o) } }
            c.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            RestoreStore.markKeyDone(ci.chatId, ci.msgId)
            true
        } catch (_: Exception) {
            uri?.let { try { c.contentResolver.delete(it, null, null) } catch (_: Exception) {} }
            false
        }
    }

    suspend fun restoreAlbum(c: Context, folder: String, onProgress: ((Int, Int) -> Unit)? = null): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val items = Db.allCloudMany(Prefs.galleryChats() + listOf(Prefs.secretChatId).filter { it != 0L }).filter { it.folder == folder }
        RestoreStore.enqueue(items.map { RestoreLogic.fromCloud(it) })
        onProgress?.invoke(0, items.size)
        0 to items.size
    }

    // ---------- Índice invisível de metadados ----------
    suspend fun findIndexMessage(chat: Long): TdApi.Message? {
        val known = Prefs.indexId(chat)
        if (known != 0L) {
            try {
                val m = Td.send(TdApi.GetMessage(chat, known), 15_000)
                if (isIndexMessage(m)) return m
            } catch (_: Exception) {}
        }
        try {
            val found = Td.send(TdApi.SearchChatMessages().apply {
                chatId = chat
                query = Meta.INDEX_FILE
                fromMessageId = 0
                offset = 0
                limit = 20
                filter = TdApi.SearchMessagesFilterDocument()
            }, 20_000)
            found.messages?.firstOrNull { isIndexMessage(it) }?.let { return it }
        } catch (_: Exception) {}
        return null
    }

    suspend fun pullIndex(chat: Long) {
        val msg = findIndexMessage(chat) ?: return
        Prefs.setIndexId(chat, msg.id)
        val f = fileOf(msg) ?: return
        val path = Td.send(TdApi.DownloadFile(f.id, 32, 0, 0, true), 60_000).local.path.ifBlank { return }
        val recs = Meta.unpackIndex(File(path).readText())
        if (recs.isEmpty()) return
        for (r in recs) {
            val folder = when {
                r.meta.original -> ORIGINALS_FOLDER
                r.meta.folder.isNotBlank() -> r.meta.folder
                else -> "Outros"
            }
            val existing = Db.getCloud(chat, r.msgId)
            Db.putCloud(CloudItem(r.msgId, chat, r.meta.name, r.meta.mime, r.meta.size, r.meta.taken, folder, r.meta.path, r.meta.hash, existing?.mini))
        }
        Db.bump()
    }

    suspend fun pushIndex(chat: Long = Prefs.chatId) {
        if (chat == 0L) return
        val items = Db.allForIndex(chat)
        val dir = File(Td.filesDir(), "index").apply { mkdirs() }
        val f = File(dir, Meta.INDEX_FILE)
        f.writeText(Meta.packIndex(items))
        val topic = Topics.generalId(chat)
        val content = TdApi.InputMessageDocument().apply {
            document = TdApi.InputDocument().apply {
                document = TdApi.InputFileLocal(f.absolutePath)
                disableContentTypeDetection = true
            }
            caption = TdApi.FormattedText("", emptyArray())
        }
        val msg = try {
            Td.send(TdApi.SendMessage().apply {
                chatId = chat
                topicId = Topics.topic(topic)
                inputMessageContent = content
                options = sendOpts()
            }, 60_000)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) {
            f.delete(); throw e
        }
        val sent = try { Td.awaitSend(msg.id) } catch (e: Exception) { f.delete(); throw e }
        val done = sent.message ?: run { f.delete(); return }
        try { Td.send(TdApi.PinChatMessage(chat, done.id, true, false), 15_000) } catch (_: Exception) {}
        val old = Prefs.indexId(chat)
        Prefs.setIndexId(chat, done.id)
        if (old != 0L && old != done.id) {
            try { Td.send(TdApi.DeleteMessages(chat, longArrayOf(old), true), 15_000) } catch (_: Exception) {}
        }
        f.delete()
    }

    /**
     * Remove legendas antigas "#nuvem v1" (edita no Telegram) e deixa só a hashtag curta.
     * Salva os metadados no banco e atualiza o índice antes de apagar o texto enorme.
     */
    suspend fun clearOldCaptions(onProgress: ((Int, Int) -> Unit)? = null): Int = withContext(Dispatchers.IO) {
        ensureDestination()
        var cleaned = 0; var scanned = 0
        for (chat in Prefs.destChats()) {
            try { pullIndex(chat) } catch (_: Exception) {}
            val topics = try { Topics.list(chat) } catch (_: Exception) { emptyList() }
            val topicIds = if (topics.isEmpty()) listOf(0) else topics.map { it.forumTopicId }
            for (topicId in topicIds) {
                var from = 0L; var emptyRounds = 0; var pages = 0
                while (true) {
                    val r = try {
                        if (topicId != 0) Td.send(TdApi.GetForumTopicHistory(chat, topicId, from, 0, 100), 20_000)
                        else Td.send(TdApi.GetChatHistory().apply { chatId = chat; fromMessageId = from; offset = 0; limit = 100; onlyLocal = false }, 20_000)
                    } catch (e: TdException) {
                        if (e.code == 408 && from == 0L && pages == 0) break
                        throw e
                    }
                    val msgs = r.messages ?: emptyArray()
                    for (m in msgs) {
                        scanned++
                        val cap = captionOf(m) ?: continue
                        if (!Meta.hasLegacyCaption(cap)) continue
                        val item = toCloud(m)
                        item?.let { Db.putCloud(it); Db.bump() }
                        val capNew = if (item != null) Classify.shortCaption(item.taken, item.folder, item.folder == ORIGINALS_FOLDER) else ""
                        try {
                            Td.send(TdApi.EditMessageCaption().apply {
                                chatId = chat; messageId = m.id
                                caption = TdApi.FormattedText(capNew, emptyArray())
                            }, 20_000)
                            cleaned++
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e
                        } catch (e: TdException) {
                            if (e.code == 429) {
                                kotlinx.coroutines.delay(3_000)
                                try {
                                    Td.send(TdApi.EditMessageCaption().apply {
                                        chatId = chat; messageId = m.id
                                        caption = TdApi.FormattedText(capNew, emptyArray())
                                    }, 20_000)
                                    cleaned++
                                } catch (_: Exception) {}
                            }
                        } catch (_: Exception) {}
                        onProgress?.invoke(cleaned, scanned)
                    }
                    val s = ChatHistoryWalk.next(from, emptyRounds, msgs.map { it.id }.toLongArray(), true, 0, pages)
                    from = s.nextFromId; emptyRounds = s.emptyRounds; pages = s.pages
                    if (s.done) break
                }
            }
            try { pushIndex(chat) } catch (_: Exception) {}
        }
        cleaned
    }


    fun toDupItem(m: TdApi.Message): DupItem? {
        val ci = toCloud(m) ?: return null
        val r = remoteOf(m)
        return DupItem(
            m.id, m.chatId, ci.name, ci.mime, ci.size, ci.taken, m.date, ci.folder, ci.hash,
            r?.uniqueId?.ifBlank { ci.uniqueId } ?: ci.uniqueId,
            ci.folder == ORIGINALS_FOLDER || (Meta.parse(captionOf(m))?.original == true),
        )
    }

    suspend fun collectDupItems(onProgress: ((Int) -> Unit)? = null): List<DupItem> = withContext(Dispatchers.IO) {
        try { syncIndex { onProgress?.invoke(it) } } catch (_: Exception) {}
        val out = ArrayList<DupItem>()
        val chats = Prefs.allKnownChats()
        for (chat in chats) {
            val topics = try { Topics.list(chat) } catch (_: Exception) { emptyList() }
            val topicIds = if (topics.isEmpty()) listOf(0) else topics.map { it.forumTopicId }
            for (topicId in topicIds) {
                var from = 0L; var emptyRounds = 0; var pages = 0
                while (true) {
                    val r = try {
                        if (topicId != 0) Td.send(TdApi.GetForumTopicHistory(chat, topicId, from, 0, 100), 20_000)
                        else Td.send(TdApi.GetChatHistory().apply { chatId = chat; fromMessageId = from; offset = 0; limit = 100; onlyLocal = false }, 20_000)
                    } catch (e: TdException) {
                        if (e.code == 408 && from == 0L && pages == 0) break else throw e
                    }
                    val msgs = r.messages ?: emptyArray()
                    for (m in msgs) toDupItem(m)?.let { out += it }
                    onProgress?.invoke(out.size)
                    val s = ChatHistoryWalk.next(from, emptyRounds, msgs.map { it.id }.toLongArray(), true, 0, pages)
                    from = s.nextFromId; emptyRounds = s.emptyRounds; pages = s.pages
                    if (s.done) break
                }
            }
        }
        out
    }

    /** Prévia instantânea: monta as duplicadas a partir do índice salvo no celular, sem ir ao Telegram. */
    fun dupItemsFromDb(): List<DupItem> = try {
        Db.allCloudEverywhere().map { ci ->
            DupItem(ci.msgId, ci.chatId, ci.name, ci.mime, ci.size, ci.taken, (ci.taken / 1000L).toInt(), ci.folder, ci.hash,
                ci.uniqueId, ci.folder == ORIGINALS_FOLDER)
        }
    } catch (_: Exception) { emptyList() }

    /**
     * Lê o Telegram inteiro bem mais rápido: vários tópicos/chats ao mesmo tempo (antes era um de cada vez).
     * Pula o syncIndex (a própria varredura já traz tudo).
     */
    suspend fun collectDupItemsFast(paralelo: Int = 6, onProgress: ((Int) -> Unit)? = null): List<DupItem> = withContext(Dispatchers.IO) {
        val out = java.util.concurrent.ConcurrentLinkedQueue<DupItem>()
        val total = java.util.concurrent.atomic.AtomicInteger(0)
        val chats = (listOf(Prefs.chatId) + Prefs.allKnownChats()).filter { it != 0L }.distinct()
        val jobs = ArrayList<Pair<Long, Int>>()
        for (chat in chats) {
            val topics = try { Topics.list(chat) } catch (_: Exception) { emptyList() }
            if (topics.isEmpty()) jobs += chat to 0 else {
                topics.forEach { jobs += chat to it.forumTopicId }
                jobs += chat to 0   // mensagens fora dos tópicos (Geral)
            }
        }
        val sem = kotlinx.coroutines.sync.Semaphore(paralelo.coerceIn(1, 12))
        val vistos = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        coroutineScope {
            jobs.map { (chat, topicId) ->
                async {
                    sem.withPermit {
                        var from = 0L; var emptyRounds = 0; var pages = 0
                        while (isActive) {
                            val r = try {
                                if (topicId != 0) Td.send(TdApi.GetForumTopicHistory(chat, topicId, from, 0, 100), 30_000)
                                else Td.send(TdApi.GetChatHistory().apply { chatId = chat; fromMessageId = from; offset = 0; limit = 100; onlyLocal = false }, 30_000)
                            } catch (e: kotlinx.coroutines.CancellationException) { throw e
                            } catch (e: TdException) {
                                val sec = floodWaitSeconds(e.message)
                                if (sec != null) { delay((sec + 1) * 1000L); continue }
                                if (e.code == 408 && from == 0L && pages == 0) break else throw e
                            }
                            val msgs = r.messages ?: emptyArray()
                            for (m in msgs) toDupItem(m)?.let { if (vistos.add("${it.chatId}:${it.msgId}")) { out += it; total.incrementAndGet() } }
                            onProgress?.invoke(total.get())
                            val s = ChatHistoryWalk.next(from, emptyRounds, msgs.map { it.id }.toLongArray(), true, 0, pages)
                            from = s.nextFromId; emptyRounds = s.emptyRounds; pages = s.pages
                            if (s.done) break
                        }
                    }
                }
            }.forEach { it.await() }
        }
        out.toList()
    }

    /**
     * Apaga só o que o usuário marcou. Segurança: nunca apaga todas as cópias de um grupo
     * (se tudo de um grupo estiver marcado, a mais antiga fica).
     */
    suspend fun deleteSelectedDups(groups: List<List<DupItem>>, selected: Set<String>, onProgress: ((Int, Int) -> Unit)? = null): Int = withContext(Dispatchers.IO) {
        val alvo = ArrayList<DupItem>()
        for (g in groups) {
            val marcados = g.filter { "${it.chatId}:${it.msgId}" in selected }
            if (marcados.isEmpty()) continue
            alvo += if (marcados.size >= g.size) marcados.sortedWith(Dedup::olderFirst).drop(1) else marcados
        }
        val byChat = alvo.groupBy { it.chatId }
        var done = 0
        val total = alvo.size
        for ((chat, items) in byChat) {
            for (chunk in items.map { it.msgId }.distinct().chunked(100)) {
                var tries = 0
                while (tries < 6) {
                    try {
                        Td.send(TdApi.DeleteMessages(chat, chunk.toLongArray(), true), 30_000)
                        break
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e
                    } catch (e: TdException) {
                        val sec = floodWaitSeconds(e.message) ?: if (e.code == 429) 5 else null
                        if (sec != null) { delay((sec + 1) * 1000L); tries++ } else throw e
                    }
                }
                for (id in chunk) try { Db.deleteCloud(chat, id) } catch (_: Exception) {}
                done += chunk.size
                onProgress?.invoke(done, total)
            }
        }
        for (chat in byChat.keys) try { pushIndex(chat) } catch (_: Exception) {}
        Db.bump()
        done
    }

    suspend fun scanDuplicates(onProgress: ((Int) -> Unit)? = null): DupPlan =
        Dedup.plan(collectDupItems(onProgress))

    suspend fun deleteDuplicates(plan: DupPlan, onProgress: ((Int, Int) -> Unit)? = null): Int = withContext(Dispatchers.IO) {
        // DESLIGADO: nada é apagado da nuvem em massa
        if (true) return@withContext 0
        val byChat = plan.delete.groupBy { it.chatId }
        var done = 0
        val total = plan.delete.size
        for ((chat, items) in byChat) {
            for (chunk in items.map { it.msgId }.distinct().chunked(100)) {
                var pending = chunk
                var tries = 0
                while (pending.isNotEmpty() && tries < 5) {
                    try {
                        Td.send(TdApi.DeleteMessages(chat, pending.toLongArray(), true), 30_000)
                        break
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e
                    } catch (e: TdException) {
                        val sec = floodWaitSeconds(e.message) ?: if (e.code == 429) 5 else null
                        if (sec != null) {
                            kotlinx.coroutines.delay((sec + 1) * 1000L)
                            tries++
                        } else throw e
                    }
                }
                for (id in chunk) try { Db.deleteCloud(chat, id) } catch (_: Exception) {}
                done += chunk.size
                onProgress?.invoke(done, total)
            }
        }
        for (chat in byChat.keys) try { pushIndex(chat) } catch (_: Exception) {}
        Db.bump()
        done
    }

}
