package br.geracaoai.nuvem

import br.geracaoai.nuvem.data.Dedup
import br.geracaoai.nuvem.data.DupItem
import org.junit.Assert.*
import org.junit.Test

class DedupTest {
    private fun item(
        id: Long, hash: String = "h", size: Long = 100, date: Int = id.toInt(),
        name: String = "a.jpg", mime: String = "image/jpeg", original: Boolean = false,
        unique: String = "", taken: Long = date * 1000L, folder: String = "Camera",
    ) = DupItem(id, 1, name, mime, size, taken, date, folder, hash, unique, original)

    @Test fun keepsOldestPhotoAndItsOriginal() {
        val photo1 = item(10, date = 100)
        val photo2 = item(20, date = 200)
        val orig1 = item(11, date = 101, mime = "image/jpeg", original = true, name = "a.jpg")
        val orig2 = item(21, date = 201, mime = "image/jpeg", original = true, name = "a.jpg")
        val plan = Dedup.plan(listOf(photo2, orig2, photo1, orig1))
        assertEquals(setOf(10L, 11L), plan.keep.map { it.msgId }.toSet())
        assertEquals(setOf(20L, 21L), plan.delete.map { it.msgId }.toSet())
        assertEquals(1, plan.deletePhotos)
        assertEquals(1, plan.deleteDocs)
        assertTrue("duplicados" in plan.preview)
    }

    @Test fun videosAreDedupedToo() {
        val a = item(1, hash = "vid", size = 5_000, name = "v.mp4", mime = "video/mp4", date = 50)
        val b = item(2, hash = "vid", size = 5_000, name = "v.mp4", mime = "video/mp4", date = 80)
        val plan = Dedup.plan(listOf(b, a))
        assertEquals(listOf(1L), plan.keep.map { it.msgId })
        assertEquals(listOf(2L), plan.delete.map { it.msgId })
        assertEquals(1, plan.deleteVideos)
        assertEquals(0, plan.deletePhotos)
        assertTrue("vídeo" in plan.preview)
    }

    @Test fun mesmoNomeETamanhoSemHashNaoEhCerteza() {
        val a = item(3, hash = "", size = 200, name = "nota.pdf", mime = "application/pdf", date = 10, unique = "")
        val b = item(4, hash = "", size = 200, name = "nota.pdf", mime = "application/pdf", date = 11, unique = "")
        assertNull(Dedup.groupKey(b))
        assertTrue(Dedup.plan(listOf(a, b)).delete.isEmpty())
        // foto com mesmo nome e tamanho, mas em dias diferentes: pode ser outra foto
        assertTrue(Dedup.plan(listOf(foto(1, "IMG_0001.jpg", 900, 1_000_000), foto(2, "IMG_0001.jpg", 900, 90_000_000))).delete.isEmpty())
    }

    @Test fun uniqueIdPlusSizeGroupsWhenHashMissing() {
        val a = item(5, hash = "", size = 999, name = "x.jpg", unique = "uid-1", date = 1)
        val b = item(6, hash = "", size = 999, name = "y.jpg", unique = "uid-1", date = 2)
        val plan = Dedup.plan(listOf(a, b))
        assertEquals(listOf(5L), plan.keep.map { it.msgId })
        assertEquals(listOf(6L), plan.delete.map { it.msgId })
    }

    @Test fun uniqueIdDoesNotMergePhotoAndOriginalOfDifferentIds() {
        val photo = item(7, hash = "", size = 80, name = "a.jpg", unique = "comp", date = 1)
        val orig = item(8, hash = "", size = 800, name = "a.jpg", unique = "orig", date = 2, original = true)
        val plan = Dedup.plan(listOf(photo, orig))
        assertTrue(plan.delete.isEmpty())
        assertEquals(2, plan.keep.size)
    }

    @Test fun singlesAreKept() {
        val plan = Dedup.plan(listOf(item(1, hash = "a"), item(2, hash = "b", mime = "video/mp4", name = "b.mp4")))
        assertTrue(plan.delete.isEmpty())
        assertEquals(2, plan.keep.size)
    }

    @Test fun claimHashPreventsSecondEnqueue() {
        val seen = HashSet<String>()
        assertTrue(Dedup.claimHash(seen, "abc", 10))
        assertFalse(Dedup.claimHash(seen, "abc", 10))
        assertTrue(Dedup.claimHash(seen, "abc", 11))
        assertTrue(Dedup.claimHash(seen, "zzz", 10))
        assertTrue(Dedup.claimHash(seen, "", 10)) // no hash: don't block
    }

    @Test fun olderPrefersMessageDate() {
        val newer = item(100, date = 5, taken = 1)
        val older = item(200, date = 1, taken = 9_999)
        assertEquals(200L, Dedup.plan(listOf(newer, older)).keep.single().msgId)
    }

    // ---- cópias quase iguais (mandadas de novo depois de restaurar) ----
    private fun sig(seed: Int): ByteArray { val r = java.util.Random(seed.toLong()); return ByteArray(256) { (r.nextInt(201) - 100).toByte() } }
    private fun ruido(b: ByteArray, seed: Int, amp: Int): ByteArray { val r = java.util.Random(seed.toLong()); return ByteArray(b.size) { (b[it] + r.nextInt(2 * amp + 1) - amp).coerceIn(-127, 127).toByte() } }
    private fun foto(id: Long, name: String, size: Long, taken: Long, hash: String = "h$id", fina: ByteArray? = null, folder: String = "Camera") =
        DupItem(id, 1, name, "image/jpeg", size, taken, 0, folder, hash, "", false, fina, 40, 30)

    @Test fun fotoRestauradaEMandadaDeNovoEhDuplicada() {
        val s = sig(1)
        val a = foto(1, "IMG_2024.jpg", 2_000_000, 1_700_000_000_000, fina = s)
        val b = foto(2, "IMG_2024 (1).jpeg", 180_000, 1_700_000_000_000, fina = ruido(s, 9, 4), folder = "Restaurados")
        val p = Dedup.plan(listOf(a, b))
        assertEquals(listOf(1L), p.keep.map { it.msgId })
        assertEquals(listOf(2L), p.delete.map { it.msgId })
        assertEquals(1, p.grupos.size)
        assertEquals(2L, p.grupos[0].sobra.single().msgId)
    }

    @Test fun mesmoNomeEMesmaDataSemPreviaNaoApaga() {
        // sem a imagem para comparar não dá certeza absoluta
        val p = Dedup.plan(listOf(foto(1, "foto_praia.jpg", 900, 5_000), foto(2, "foto_praia.jpg", 300, 6_500)))
        assertTrue(p.delete.isEmpty())
    }

    @Test fun mesmoNomeEmDiasDiferentesNaoJunta() {
        val p = Dedup.plan(listOf(foto(1, "IMG_0001.jpg", 900, 1_000_000), foto(2, "IMG_0001.jpg", 800, 90_000_000)))
        assertTrue(p.delete.isEmpty())
    }

    @Test fun mesmoNomeEMesmaDataMasImagemDiferenteNaoJunta() {
        val p = Dedup.plan(listOf(foto(1, "IMG_0001.jpg", 900, 5_000, fina = sig(1)), foto(2, "IMG_0001.jpg", 800, 5_000, fina = sig(2))))
        assertTrue(p.delete.isEmpty())
    }

    @Test fun fotosDeNomesDiferentesNuncaJuntam() {
        val s = sig(3)
        // mesmo idênticas e no mesmo segundo (rajada): nomes diferentes = fotos diferentes, não apaga
        val iguais = Dedup.plan(listOf(foto(1, "a.jpg", 900, 10_000, fina = s), foto(2, "b.jpg", 500, 10_500, fina = s.copyOf())))
        assertTrue(iguais.delete.isEmpty())
    }

    @Test fun nomeGenericoNaoJuntaSozinho() {
        val p = Dedup.plan(listOf(foto(1, "foto.jpg", 900, 0), foto(2, "foto.jpg", 300, 0)))
        assertTrue(p.delete.isEmpty())
    }

    @Test fun videoMandadoDeNovoJuntaPeloNomeDataEImagem() {
        val s = sig(7)
        fun v(id: Long, name: String, size: Long, taken: Long, fina: ByteArray? = s) =
            DupItem(id, 1, name, "video/mp4", size, taken, 0, "Camera", "h$id", "", false, fina, 40, 30)
        assertEquals(1, Dedup.plan(listOf(v(1, "VID_1.mp4", 10_000_000, 7_000), v(2, "VID_1 (1).mp4", 7_000_000, 7_000, ruido(s, 2, 3)))).deleteCount)
        // tamanho muito diferente, data diferente ou imagem diferente: não junta
        assertTrue(Dedup.plan(listOf(v(1, "VID_1.mp4", 10_000_000, 7_000), v(2, "VID_1.mp4", 2_000_000, 7_000))).delete.isEmpty())
        assertTrue(Dedup.plan(listOf(v(1, "VID_1.mp4", 10_000_000, 7_000), v(2, "VID_1.mp4", 9_000_000, 80_000_000))).delete.isEmpty())
        assertTrue(Dedup.plan(listOf(v(1, "VID_1.mp4", 10_000_000, 7_000), v(2, "VID_1.mp4", 9_000_000, 7_000, sig(8)))).delete.isEmpty())
        // sem prévia: só se o tamanho for exatamente o mesmo
        assertTrue(Dedup.plan(listOf(v(1, "VID_1.mp4", 10_000_000, 7_000, null), v(2, "VID_1.mp4", 9_000_000, 7_000, null))).delete.isEmpty())
    }

    @Test fun sempreFicaPeloMenosUmDeCada() {
        val s = sig(4)
        val itens = (1..6).map { foto(it.toLong(), "IMG_9.jpg", 1000L * it, 9_000, hash = "mesmo", fina = s) }
        val p = Dedup.plan(itens)
        assertEquals(5, p.deleteCount)
        assertEquals(listOf(1L), p.keep.map { it.msgId })
    }

    @Test fun fotoEOriginalDelaNaoSaoDuplicadas() {
        val a = foto(1, "IMG_5.jpg", 200_000, 5_000)
        val o = DupItem(2, 1, "IMG_5.jpg", "image/jpeg", 3_000_000, 5_000, 0, "\u0001originais", "x", "", true)
        assertTrue(Dedup.plan(listOf(a, o)).delete.isEmpty())
    }

    @Test fun nomeBaseTiraExtensaoECopia() {
        assertEquals("img_1", Dedup.nomeBase("IMG_1 (2).JPEG"))
        assertEquals("img_1", Dedup.nomeBase("img_1.jpg"))
        assertEquals("relatorio.final", Dedup.nomeBase("relatorio.final.pdf"))
    }

    @Test fun muitasFotosRapido() {
        val itens = (1..20_000).map { foto(it.toLong(), "IMG_$it.jpg", 1000L + it, it * 10_000L, fina = sig(it)) }
        val t = System.currentTimeMillis()
        val p = Dedup.plan(itens)
        assertTrue(p.delete.isEmpty())
        assertTrue("demorou ${System.currentTimeMillis() - t} ms", System.currentTimeMillis() - t < 10_000)
    }

    @Test fun qualquerChaveIgualJunta() {
        // uma cópia tem hash na legenda e a outra não, mas é o mesmo arquivo do Telegram
        val a = DupItem(1, 1, "a.jpg", "image/jpeg", 500, 0, 10, "Pamela", "q:aaa", "UID", false)
        val b = DupItem(2, 1, "b.jpg", "image/jpeg", 500, 0, 20, "Pamela", "", "UID", false)
        // reenviada: outro id do Telegram e hash de outro tipo, mas o conteúdo conferido é igual
        val c = DupItem(3, 1, "c.jpg", "image/jpeg", 700, 0, 30, "Pamela", "sha-x", "U3", false, conteudo = "q:igual")
        val d = DupItem(4, 1, "d.jpg", "image/jpeg", 700, 0, 40, "Pamela", "sha-y", "U4", false, conteudo = "q:igual")
        val e = DupItem(5, 1, "e.jpg", "image/jpeg", 700, 0, 50, "Pamela", "sha-z", "U5", false, conteudo = "q:outro")
        val p = Dedup.plan(listOf(a, b, c, d, e))
        assertEquals(setOf(2L, 4L), p.delete.map { it.msgId }.toSet())
    }
}
