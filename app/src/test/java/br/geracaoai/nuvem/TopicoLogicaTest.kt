package br.geracaoai.nuvem

import br.geracaoai.nuvem.data.EscolhaTopico
import br.geracaoai.nuvem.data.TopicoLogica
import org.junit.Assert.*
import org.junit.Test

class TopicoLogicaTest {
    @Test fun guardaELembraAEscolha() {
        val e = EscolhaTopico(-1001234567890L, "Patrimônio", 42, "Câmera")
        assertEquals(e, TopicoLogica.decodificar(TopicoLogica.codificar(e)))
        val inteiro = EscolhaTopico(-100999L, "Grupo", 0, "")
        assertEquals(inteiro, TopicoLogica.decodificar(TopicoLogica.codificar(inteiro)))
        assertTrue(inteiro.inteiro)
        assertEquals("Patrimônio › Câmera", e.rotulo)
        assertNull(TopicoLogica.decodificar(null)); assertNull(TopicoLogica.decodificar("")); assertNull(TopicoLogica.decodificar("lixo"))
    }

    @Test fun buscaIgnoraAcento() {
        assertTrue(TopicoLogica.combina("Patrimônio", "patrimonio"))
        assertTrue(TopicoLogica.combina("Patrimônio", ""))
        assertFalse(TopicoLogica.combina("Família", "trabalho"))
    }

    @Test fun gruposDoBackupPrimeiro() {
        data class G(val t: String, val b: Boolean, val f: Boolean)
        val l = TopicoLogica.ordenarGrupos(listOf(G("Zeta", false, true), G("Ábaco", false, false), G("Patrimônio", true, true), G("Amigos", false, true)), { it.t }, { it.b }, { it.f })
        assertEquals(listOf("Patrimônio", "Amigos", "Zeta", "Ábaco"), l.map { it.t })
    }

    @Test fun paginacaoDeTopicosParaNoFim() {
        val a = Triple(0, 0L, 0); val b = Triple(100, 5L, 7)
        assertTrue(TopicoLogica.continuarTopicos(100, 100, a, b, 1))
        assertFalse(TopicoLogica.continuarTopicos(0, 0, b, b, 2))          // página vazia
        assertFalse(TopicoLogica.continuarTopicos(100, 0, a, b, 2))        // nada novo
        assertFalse(TopicoLogica.continuarTopicos(30, 30, b, b, 2))        // cursor não andou
        assertFalse(TopicoLogica.continuarTopicos(30, 30, b, a, 2))        // cursor zerado = fim
        assertFalse(TopicoLogica.continuarTopicos(100, 100, a, b, 500))    // trava de segurança
    }

    @Test fun soFotoEVideo() {
        assertTrue(TopicoLogica.ehFotoOuVideo("image/jpeg")); assertTrue(TopicoLogica.ehFotoOuVideo("video/mp4"))
        assertFalse(TopicoLogica.ehFotoOuVideo("application/pdf")); assertFalse(TopicoLogica.ehFotoOuVideo(""))
    }
}
