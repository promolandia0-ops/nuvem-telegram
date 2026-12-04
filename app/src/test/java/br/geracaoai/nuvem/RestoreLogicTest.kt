package br.geracaoai.nuvem

import br.geracaoai.nuvem.data.RestoreLogic
import org.junit.Assert.*
import org.junit.Test

class RestoreLogicTest {
    @Test fun relativePathFromAbsoluteGoesToOriginalAlbum() {
        assertEquals("DCIM/Camera/", RestoreLogic.mediaRelativePath("/storage/emulated/0/DCIM/Camera/a.jpg", "Camera", false))
        assertEquals("Movies/Segura/", RestoreLogic.mediaRelativePath("/storage/emulated/0/Movies/Segura/v.mp4", "Segura", true))
        assertEquals("DCIM/Camera/", RestoreLogic.mediaRelativePath("storage/emulated/0/DCIM/Camera/a.jpg", "Camera", false))
    }

    @Test fun alreadyRelativePathIsKept() {
        assertEquals("DCIM/Camera/", RestoreLogic.mediaRelativePath("DCIM/Camera/a.jpg", "Camera", false))
        assertEquals("Pictures/Nuvem/Viagens/", RestoreLogic.mediaRelativePath("Pictures/Nuvem/Viagens/x.jpg", "Viagens", false))
    }

    @Test fun missingOrInvalidPathFallsBackToRestaurados() {
        assertEquals("Movies/Restaurados/Câmera/", RestoreLogic.mediaRelativePath("", "Câmera", true))
        assertEquals("Pictures/Restaurados/Outros/", RestoreLogic.mediaRelativePath("", "", false))
        // caminho absoluto inválido (sem pasta de mídia conhecida)
        assertEquals("Movies/Restaurados/Segura/", RestoreLogic.mediaRelativePath("/data/user/0/foo/bar.mp4", "Segura", true))
    }

    @Test fun queueEnqueuesWithoutDuplicatesAndRetriesThenFails() {
        val a = RestoreLogic.Task(1, 10, "a.mp4", "video/mp4", 1, "Camera", "DCIM/Camera/a.mp4", 0)
        val b = RestoreLogic.Task(1, 11, "b.jpg", "image/jpeg", 1, "Camera", "DCIM/Camera/b.jpg", 0)
        var q = RestoreLogic.enqueue(emptyList(), listOf(a, b, a))
        assertEquals(2, q.size)
        q = RestoreLogic.enqueue(q, listOf(a))
        assertEquals(2, q.size)
        assertEquals(a.key, RestoreLogic.nextPending(q)!!.key)
        q = RestoreLogic.markRunning(q, a.key)
        q = RestoreLogic.markFailed(q, a.key, "rede")
        assertEquals("pending", q.first { it.key == a.key }.state)
        assertEquals(1, q.first { it.key == a.key }.attempts)
        repeat(RestoreLogic.MAX_TRIES - 1) { q = RestoreLogic.markFailed(q, a.key, "rede") }
        assertEquals("failed", q.first { it.key == a.key }.state)
        q = RestoreLogic.markDone(q, b.key)
        assertEquals(0, RestoreLogic.pendingCount(q))
        assertEquals(1, RestoreLogic.doneCount(q))
        assertEquals(1, RestoreLogic.failedCount(q))
        val again = RestoreLogic.fromJson(RestoreLogic.toJson(q))
        assertEquals(q.map { it.key to it.state }, again.map { it.key to it.state })
    }

    @Test fun ordemFotosPrimeiroDepoisVideosDoMenorProMaior() {
        fun t(id: Long, nome: String, mime: String, tam: Long) = RestoreLogic.Task(1, id, nome, mime, tam, "A", "", 0)
        val l = listOf(
            t(1, "grande.mp4", "video/mp4", 900), t(2, "b.jpg", "image/jpeg", 50), t(3, "doc.pdf", "application/pdf", 10),
            t(4, "pequeno.mp4", "video/mp4", 100), t(5, "a.jpg", "image/jpeg", 20), t(6, "sem.heic", "", 30),
        )
        assertEquals(listOf(5L, 6L, 2L, 4L, 1L, 3L), RestoreLogic.ordemRestaurar(l).map { it.msgId })
    }

    @Test fun formatoRealPelosBytes() {
        fun ftyp(brand: String) = ByteArray(4) + "ftyp".toByteArray() + brand.toByteArray() + ByteArray(20)
        assertEquals("video/mp4", RestoreLogic.tipoReal(ftyp("isom"))?.first)
        assertEquals("mov", RestoreLogic.tipoReal(ftyp("qt  "))?.second)
        assertEquals("image/heic", RestoreLogic.tipoReal(ftyp("heic"))?.first)
        assertEquals("jpg", RestoreLogic.tipoReal(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))?.second)
        assertEquals("mkv", RestoreLogic.tipoReal(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0, 0))?.second)
        assertNull(RestoreLogic.tipoReal("PK\u0003\u0004".toByteArray()))
    }

    @Test fun extensaoCertaNoNome() {
        assertEquals("video.mp4", RestoreLogic.nomeComExtensao("video.mp4", "mp4"))
        assertEquals("video.mkv", RestoreLogic.nomeComExtensao("video.mp4", "mkv"))
        assertEquals("IMG_1.jpeg", RestoreLogic.nomeComExtensao("IMG_1.jpeg", "jpg"))
        assertEquals("IMG_2.heic", RestoreLogic.nomeComExtensao("IMG_2.jpg", "heic"))
        assertEquals("clip.mp4", RestoreLogic.nomeComExtensao("clip", "mp4"))
        assertEquals("meu.video.top.mp4", RestoreLogic.nomeComExtensao("meu.video.top", "mp4"))
    }

    @org.junit.Test
    fun pastaRestaurar_umaPastaPorAlbum() {
        assertEquals("DCIM/Restaurados/Pamela/", RestoreLogic.pastaRestaurar("Pamela"))
        assertEquals("DCIM/Restaurados/WhatsApp Images/", RestoreLogic.pastaRestaurar("WhatsApp Images"))
        assertEquals("DCIM/Restaurados/a b/", RestoreLogic.pastaRestaurar("a/b"))
        assertEquals("DCIM/Restaurados/a b/", RestoreLogic.pastaRestaurar("a\\b"))
        assertEquals("DCIM/Restaurados/Outros/", RestoreLogic.pastaRestaurar(""))
    }
}
