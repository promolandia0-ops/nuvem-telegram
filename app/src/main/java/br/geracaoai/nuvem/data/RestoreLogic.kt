package br.geracaoai.nuvem.data

import org.json.JSONArray
import org.json.JSONObject

/** Caminho de destino e fila de restauração. Sem I/O. */
object RestoreLogic {
    val VALID_TOP = setOf(
        "DCIM", "Pictures", "Movies", "Download", "Downloads", "Documents",
        "Alarms", "Ringtones", "Notifications", "Podcasts", "Audiobooks", "Recordings", "Music",
    )

    fun restoreKey(chatId: Long, msgId: Long): String = "$chatId:$msgId"

    fun stripStoragePrefix(path: String): String {
        var p = path.trim().replace('\\', '/').trim('/')
        val markers = listOf("storage/emulated/0/", "storage/emulated/0", "sdcard/", "sdcard")
        val low = p.lowercase()
        for (m in markers) {
            val i = low.indexOf(m)
            if (i >= 0) {
                p = p.substring(i + m.length).trim('/')
                break
            }
        }
        if (p.startsWith("file:")) p = p.substringAfter("file:").trim('/')
        return p
    }

    fun mediaRelativePath(storedPath: String, folder: String, isVideo: Boolean): String {
        val raw = storedPath.trim()
        val fromFile = if (raw.contains('/')) stripStoragePrefix(raw).substringBeforeLast('/') else stripStoragePrefix(raw)
        val rel = fromFile.trim('/')
        val top = rel.substringBefore('/', rel)
        if (rel.isNotBlank() && top in VALID_TOP) return rel.trimEnd('/') + "/"
        val album = folder.trim().ifBlank { "Outros" }
        val base = if (isVideo) "Movies" else "Pictures"
        return "$base/Restaurados/$album/"
    }

    /**
     * Pasta ÚNICA de cada álbum restaurado: DCIM/Restaurados/<álbum>/, fotos e vídeos juntos.
     * Aparece na Galeria e em qualquer player como a pasta "<álbum>" (antes cada arquivo voltava para a pasta
     * antiga dele e ficava espalhado: "restaurou 222" mas a pasta tinha 68).
     */
    fun pastaRestaurar(folder: String): String {
        val album = folder.replace(Regex("[\\\\/:*?\"<>|\u0000-\u001f]"), " ").replace(Regex("\\s+"), " ").trim().trimStart('.').ifBlank { "Outros" }.take(60)
        return "DCIM/Restaurados/$album/"
    }

    const val MAX_TRIES = 4

    data class Task(
        val chatId: Long,
        val msgId: Long,
        val name: String,
        val mime: String,
        val size: Long,
        val folder: String,
        val path: String,
        val taken: Long,
        val attempts: Int = 0,
        val state: String = "pending", // pending, running, done, failed
        val error: String = "",
    ) {
        val key get() = restoreKey(chatId, msgId)
        val isVideo get() = mime.startsWith("video/")
        val destRel get() = mediaRelativePath(path, folder, isVideo)
    }

    fun enqueue(existing: List<Task>, incoming: List<Task>): List<Task> {
        val seen = existing.map { it.key }.toHashSet()
        val out = existing.toMutableList()
        for (t in incoming) {
            if (t.key in seen) continue
            if (t.state == "done") continue
            seen += t.key
            out += t.copy(state = "pending", attempts = 0, error = "")
        }
        return out
    }

    fun nextPending(list: List<Task>): Task? = list.firstOrNull { it.state == "pending" || it.state == "running" }

    fun markRunning(list: List<Task>, key: String): List<Task> =
        list.map { if (it.key == key) it.copy(state = "running") else it }

    fun markDone(list: List<Task>, key: String): List<Task> =
        list.map { if (it.key == key) it.copy(state = "done", error = "") else it }

    fun markFailed(list: List<Task>, key: String, error: String): List<Task> =
        list.map { t ->
            if (t.key != key) t
            else {
                val n = t.attempts + 1
                if (n < MAX_TRIES) t.copy(state = "pending", attempts = n, error = error)
                else t.copy(state = "failed", attempts = n, error = error)
            }
        }

    /** Mantém só o que já restaurou; tira pendentes, em andamento e falhas. */
    fun cancelQueue(list: List<Task>): List<Task> = list.filter { it.state == "done" }

    fun pendingCount(list: List<Task>) = list.count { it.state == "pending" || it.state == "running" }
    fun doneCount(list: List<Task>) = list.count { it.state == "done" }
    fun failedCount(list: List<Task>) = list.count { it.state == "failed" }

    fun toJson(list: List<Task>): String {
        val a = JSONArray()
        list.forEach { t ->
            a.put(JSONObject()
                .put("chatId", t.chatId).put("msgId", t.msgId).put("name", t.name)
                .put("mime", t.mime).put("size", t.size).put("folder", t.folder)
                .put("path", t.path).put("taken", t.taken).put("attempts", t.attempts)
                .put("state", t.state).put("error", t.error))
        }
        return a.toString()
    }

    fun fromJson(raw: String?): List<Task> {
        if (raw.isNullOrBlank() || raw == "[]") return emptyList()
        return try {
            val a = JSONArray(raw)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                Task(
                    o.optLong("chatId"), o.optLong("msgId"), o.optString("name"), o.optString("mime"),
                    o.optLong("size"), o.optString("folder"), o.optString("path"), o.optLong("taken"),
                    o.optInt("attempts"), o.optString("state", "pending"), o.optString("error"),
                )
            }
        } catch (_: Exception) { emptyList() }
    }

    /**
     * Formato DE VERDADE do arquivo, pelos primeiros bytes (o nome/tipo que veio do Telegram às vezes mente:
     * vídeo .mkv marcado como mp4, foto HEIC com nome .jpg…). Devolve (mime, extensão) ou null se não reconheceu.
     */
    fun tipoReal(h: ByteArray): Pair<String, String>? {
        fun b(i: Int) = if (i < h.size) h[i].toInt() and 0xFF else -1
        fun txt(i: Int, n: Int) = if (h.size >= i + n) String(h, i, n, Charsets.ISO_8859_1) else ""
        return when {
            b(0) == 0xFF && b(1) == 0xD8 && b(2) == 0xFF -> "image/jpeg" to "jpg"
            b(0) == 0x89 && txt(1, 3) == "PNG" -> "image/png" to "png"
            txt(0, 4) == "GIF8" -> "image/gif" to "gif"
            txt(0, 4) == "RIFF" && txt(8, 4) == "WEBP" -> "image/webp" to "webp"
            txt(0, 4) == "RIFF" && txt(8, 4) == "AVI " -> "video/x-msvideo" to "avi"
            txt(4, 4) == "ftyp" -> when (txt(8, 4).lowercase()) {
                "heic", "heix", "heim", "heis", "mif1", "msf1" -> "image/heic" to "heic"
                "avif", "avis" -> "image/avif" to "avif"
                "qt  " -> "video/quicktime" to "mov"
                "3gp4", "3gp5", "3gp6", "3gp7", "3gs7", "3ge6", "3gg6" -> "video/3gpp" to "3gp"
                "m4a ", "m4b ", "m4p " -> null
                else -> "video/mp4" to "mp4"
            }
            b(0) == 0x1A && b(1) == 0x45 && b(2) == 0xDF && b(3) == 0xA3 ->
                if (String(h, Charsets.ISO_8859_1).contains("webm")) "video/webm" to "webm" else "video/x-matroska" to "mkv"
            b(0) == 0x47 && b(188) == 0x47 -> "video/mp2t" to "ts"
            else -> null
        }
    }

    private val MESMA = mapOf("jpeg" to "jpg", "jpe" to "jpg", "heif" to "heic", "qt" to "mov", "m4v" to "mp4", "3gpp" to "3gp")
    private val MIDIA = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "avif", "bmp", "dng",
        "mp4", "m4v", "mov", "mkv", "webm", "3gp", "avi", "ts", "qt")

    /** Nome com a extensão certa pro formato real: troca a errada, põe se faltar, mantém se já está certa. */
    fun nomeComExtensao(nome: String, ext: String): String {
        val n = nome.trim().ifBlank { "arquivo" }
        val atual = n.substringAfterLast('.', "").lowercase()
        val norm = MESMA[atual] ?: atual
        return when {
            norm == ext -> n
            atual in MIDIA -> n.substringBeforeLast('.') + "." + ext
            else -> "$n.$ext"
        }
    }

    fun ehFoto(t: Task) = t.mime.startsWith("image/") ||
        t.name.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "dng")
    fun ehVideo(t: Task) = t.mime.startsWith("video/") ||
        t.name.substringAfterLast('.', "").lowercase() in setOf("mp4", "mkv", "mov", "3gp", "webm", "avi", "m4v")

    /** Fotos (menor → maior), depois vídeos (menor → maior), depois o resto (menor → maior). */
    fun ordemRestaurar(l: List<Task>): List<Task> = l.sortedWith(compareBy<Task>({ if (ehFoto(it)) 0 else if (ehVideo(it)) 1 else 2 }, { it.size }))

    fun fromCloud(ci: CloudItem) = Task(ci.chatId, ci.msgId, ci.name, ci.mime, ci.size, ci.folder, ci.path, ci.taken)
}
