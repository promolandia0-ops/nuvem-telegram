package br.geracaoai.nuvem.rosto

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Rostos já lidos de cada foto/vídeo do Telegram, num banco SEPARADO ("rostos.db"), fora das tabelas do backup.
 * Chave: (chat, mensagem, nível). Nível 1 = miniatura do Telegram; 2 = busca funda (foto maior / quadros do vídeo).
 * Assim uma busca repetida não analisa de novo. Só guarda números (embeddings), nunca imagens.
 */
object RostoCache {
    const val MINIATURA = 1
    const val FUNDA = 2

    @Volatile private var h: SQLiteOpenHelper? = null

    private fun db(c: Context): SQLiteDatabase {
        val atual = h ?: synchronized(this) {
            h ?: object : SQLiteOpenHelper(c.applicationContext, "rostos.db", null, 1) {
                override fun onCreate(db: SQLiteDatabase) {
                    db.execSQL("CREATE TABLE rosto(chat_id INTEGER, msg_id INTEGER, nivel INTEGER, ver INTEGER, faces BLOB, at INTEGER, PRIMARY KEY(chat_id,msg_id,nivel))")
                }
                override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {}
            }.also { h = it }
        }
        return atual.writableDatabase
    }

    /** Rostos guardados (lista vazia = olhou e não tinha rosto); null = ainda não analisado nesta versão. */
    fun ler(c: Context, chat: Long, msg: Long, nivel: Int): List<RostoLogica.Face>? = try {
        db(c).rawQuery("SELECT faces FROM rosto WHERE chat_id=? AND msg_id=? AND nivel=? AND ver=?",
            arrayOf("$chat", "$msg", "$nivel", "${RostoLogica.VERSAO_MODELO}")).use { if (it.moveToFirst()) RostoLogica.decodificar(it.getBlob(0)) else null }
    } catch (_: Exception) { null }

    fun gravar(c: Context, chat: Long, msg: Long, nivel: Int, faces: List<RostoLogica.Face>) {
        runCatching {
            db(c).insertWithOnConflict("rosto", null, ContentValues().apply {
                put("chat_id", chat); put("msg_id", msg); put("nivel", nivel); put("ver", RostoLogica.VERSAO_MODELO)
                put("faces", RostoLogica.codificar(faces)); put("at", System.currentTimeMillis())
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    /** "Esquecer os rostos analisados" (só o cache desta busca; não mexe em mais nada). */
    fun limpar(c: Context) { runCatching { db(c).delete("rosto", null, null) } }
}
