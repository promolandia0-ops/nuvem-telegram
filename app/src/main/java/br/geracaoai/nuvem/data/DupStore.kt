package br.geracaoai.nuvem.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Estado da busca de duplicadas. Fica salvo em arquivo: aparece de novo mesmo se o app for fechado. */
object DupStore {
    data class State(
        val scanning: Boolean = false,
        val deleting: Boolean = false,
        val progress: String = "",
        val groups: List<List<DupItem>> = emptyList(),
        val preview: Boolean = false,      // true = só o índice do celular (ainda conferindo no Telegram)
        val result: String? = null,
        val updatedAt: Long = 0,
    ) {
        val copies get() = groups.sumOf { it.size - 1 }
        val wasted get() = groups.sumOf { g -> g.drop(1).sumOf { it.size.coerceAtLeast(0) } }
    }

    val state = MutableStateFlow(State())
    val selected = MutableStateFlow<Set<String>>(emptySet())
    private var file: File? = null

    fun key(i: DupItem) = "${i.chatId}:${i.msgId}"

    fun init(c: Context) {
        if (file != null) return
        file = File(c.filesDir, "duplicadas.json")
        load()
    }

    fun update(f: (State) -> State) { state.value = f(state.value) }

    fun setGroups(groups: List<List<DupItem>>, preview: Boolean, defaultSel: Set<String>) {
        state.value = state.value.copy(groups = groups, preview = preview, updatedAt = System.currentTimeMillis())
        val valid = groups.flatten().map { key(it) }.toHashSet()
        // mantém o que o usuário já desmarcou/marcou quando possível
        selected.value = if (preview || selected.value.isEmpty()) defaultSel else (selected.value intersect valid).ifEmpty { defaultSel }
        save()
    }

    fun toggle(i: DupItem) { val k = key(i); selected.value = if (k in selected.value) selected.value - k else selected.value + k; save() }
    fun selectAllCopies() { selected.value = state.value.groups.flatMap { it.drop(1) }.map { key(it) }.toSet(); save() }
    fun clearSelection() { selected.value = emptySet(); save() }

    fun removeDeleted(keys: Set<String>) {
        val g = state.value.groups.map { grp -> grp.filter { key(it) !in keys } }.filter { it.size > 1 }
        state.value = state.value.copy(groups = g)
        selected.value = selected.value - keys
        save()
    }

    private fun save() {
        val f = file ?: return
        try {
            val o = JSONObject()
            o.put("updatedAt", state.value.updatedAt)
            o.put("preview", state.value.preview)
            o.put("sel", JSONArray(selected.value.toList()))
            o.put("groups", JSONArray(state.value.groups.map { g -> JSONArray(g.map { toJson(it) }) }))
            val tmp = File(f.path + ".tmp"); tmp.writeText(o.toString()); tmp.renameTo(f)
        } catch (_: Exception) {}
    }

    private fun load() {
        val f = file ?: return
        if (!f.exists()) return
        try {
            val o = JSONObject(f.readText())
            val ga = o.optJSONArray("groups") ?: JSONArray()
            val groups = (0 until ga.length()).map { gi -> val a = ga.getJSONArray(gi); (0 until a.length()).map { fromJson(a.getJSONObject(it)) } }
            val sa = o.optJSONArray("sel") ?: JSONArray()
            state.value = State(groups = groups, preview = o.optBoolean("preview"), updatedAt = o.optLong("updatedAt"))
            selected.value = (0 until sa.length()).map { sa.getString(it) }.toSet()
        } catch (_: Exception) {}
    }

    private fun toJson(i: DupItem) = JSONObject().apply {
        put("m", i.msgId); put("c", i.chatId); put("n", i.name); put("t", i.mime); put("s", i.size); put("k", i.taken)
        put("d", i.date); put("f", i.folder); put("h", i.hash); put("u", i.uniqueId); put("o", i.isOriginal)
    }
    private fun fromJson(o: JSONObject) = DupItem(
        o.getLong("m"), o.getLong("c"), o.optString("n"), o.optString("t"), o.optLong("s"), o.optLong("k"),
        o.optInt("d"), o.optString("f"), o.optString("h"), o.optString("u"), o.optBoolean("o"),
    )
}
