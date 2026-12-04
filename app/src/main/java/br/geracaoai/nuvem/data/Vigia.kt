package br.geracaoai.nuvem.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Modo diagnóstico: fica de olho no app o tempo todo, sem pesar.
 * - Tela travada: se a tela fica mais de 0,7 s sem responder, anota quanto tempo e ONDE travou (o código que estava rodando).
 * - Velocidade da internet do app (baixando e enviando).
 * - Memória, espaço, bateria e economia de energia.
 */
object Vigia {
    data class Travada(val quando: Long, val ms: Long, val onde: String)
    data class Agora(
        val baixandoKBs: Long = 0, val enviandoKBs: Long = 0,
        val memoriaMB: Long = 0, val memoriaMaxMB: Long = 0,
        val livreGB: Double = 0.0, val economia: Boolean = false, val bateria: Int = -1,
        val internet: String = "?",
    )

    val agora = MutableStateFlow(Agora())
    val travadas = MutableStateFlow<List<Travada>>(emptyList())
    @Volatile private var iniciado = false

    fun iniciar(c: Context) {
        if (iniciado) return
        iniciado = true
        val app = c.applicationContext
        val main = Handler(Looper.getMainLooper())
        Thread({
            val uid = android.os.Process.myUid()
            var rx = TrafficStats.getUidRxBytes(uid); var tx = TrafficStats.getUidTxBytes(uid)
            var tAnt = SystemClock.elapsedRealtime()
            var ultimoAgora = 0L
            while (true) {
                // 1) a tela responde?
                val rodou = java.util.concurrent.atomic.AtomicBoolean(false)
                val postado = SystemClock.elapsedRealtime()
                main.post { rodou.set(true) }
                var pilha: String? = null
                while (!rodou.get()) {
                    Thread.sleep(50)
                    val esp = SystemClock.elapsedRealtime() - postado
                    if (esp > 700 && pilha == null) pilha = onde()
                    if (esp > 30_000) break
                }
                val ms = SystemClock.elapsedRealtime() - postado
                if (ms > 700) {
                    val t = Travada(System.currentTimeMillis(), ms, pilha ?: "?")
                    travadas.value = (travadas.value + t).takeLast(30)
                    DiagLog.log("TRAVOU", "tela parada ${"%.1f".format(ms / 1000.0)} s em: ${t.onde}")
                }
                // 2) números a cada ~1 s
                val agoraMs = SystemClock.elapsedRealtime()
                if (agoraMs - ultimoAgora >= 1000) {
                    val r = TrafficStats.getUidRxBytes(uid); val s = TrafficStats.getUidTxBytes(uid)
                    val dt = (agoraMs - tAnt).coerceAtLeast(1)
                    val rt = Runtime.getRuntime()
                    agora.value = Agora(
                        baixandoKBs = ((r - rx).coerceAtLeast(0) * 1000 / dt) / 1024,
                        enviandoKBs = ((s - tx).coerceAtLeast(0) * 1000 / dt) / 1024,
                        memoriaMB = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024),
                        memoriaMaxMB = rt.maxMemory() / (1024 * 1024),
                        livreGB = runCatching { StatFs("/storage/emulated/0").availableBytes / 1e9 }.getOrDefault(0.0),
                        economia = runCatching { (app.getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode }.getOrDefault(false),
                        bateria = runCatching { (app.getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }.getOrDefault(-1),
                        internet = internet(app),
                    )
                    rx = r; tx = s; tAnt = agoraMs; ultimoAgora = agoraMs
                }
                Thread.sleep(500)
            }
        }, "vigia").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    /** As linhas do NOSSO código que a tela estava rodando quando travou. */
    private fun onde(): String = try {
        val st = Looper.getMainLooper().thread.stackTrace
        val nossas = st.filter { it.className.startsWith("br.geracaoai") }.take(4)
        (nossas.ifEmpty { st.take(4).toList() }).joinToString(" ← ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
    } catch (_: Throwable) { "?" }

    private fun internet(c: Context): String = try {
        val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val cap = cm.getNetworkCapabilities(cm.activeNetwork)
        when {
            cap == null -> "sem internet"
            cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            cap.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "dados móveis"
            else -> "outra"
        }
    } catch (_: Exception) { "?" }
}
