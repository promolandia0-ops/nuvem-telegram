package br.geracaoai.nuvem

import br.geracaoai.nuvem.rosto.RostoLogica
import br.geracaoai.nuvem.rosto.RostoMat
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class RostoLogicaTest {
    private val dim = 128
    private fun Random.gauss(): Float { val u = nextDouble().coerceAtLeast(1e-9); val v = nextDouble(); return (Math.sqrt(-2 * Math.log(u)) * Math.cos(2 * Math.PI * v)).toFloat() }
    private fun unit(r: Random) = RostoMat.normalizar(FloatArray(dim) { r.gauss() })
    /** Observação ruidosa de uma identidade (sigma 0,065 → cosseno entre 2 obs. da mesma pessoa ≈ 0,65, como o SFace). */
    private fun obsDe(id: FloatArray, r: Random, sigma: Float = 0.065f) = RostoMat.normalizar(FloatArray(dim) { id[it] + sigma * r.gauss() })

    @Test fun planoReferenciaUmQuadroPorSegundoAte40() {
        val p = RostoLogica.planoReferencia(10_000)
        assertEquals(10, p.size)
        assertEquals(500L, p.first()); assertEquals(9_500L, p.last())
        assertEquals(40, RostoLogica.planoReferencia(10 * 60_000).size)
        assertEquals(listOf(0L), RostoLogica.planoReferencia(0))
        assertEquals(1, RostoLogica.planoReferencia(400).size)
        assertTrue(RostoLogica.planoReferencia(600_000).all { it in 0..600_000 })
    }

    @Test fun planoFundoEspalhadoSemRepetir() {
        val p = RostoLogica.planoFundo(8_000, 4)
        assertEquals(4, p.size)
        assertEquals(RostoLogica.FUNDO_QUADROS, RostoLogica.planoFundo(8_000).size)
        assertEquals(90, RostoLogica.quadrosPara(180_000))      // 3 min -> 1 a cada 2 s
        assertEquals(90, RostoLogica.quadrosPara(3_600_000))    // limite
        assertEquals(p.toSet().size, p.size)
        assertEquals(listOf(1_000L, 3_000L, 5_000L, 7_000L), p.sorted())
        assertEquals(5_000L, p.first())   // começa pelo meio
        assertTrue(RostoLogica.planoFundo(0).isEmpty())
        for (n in 1..12) assertEquals((0 until n).toList(), RostoLogica.ordemEspalhada(n).sorted())
    }

    @Test fun mediaENormalizada() {
        val a = floatArrayOf(1f, 0f); val b = floatArrayOf(0f, 1f)
        val m = RostoLogica.media(listOf(a, b))!!
        assertEquals(1f, m[0] * m[0] + m[1] * m[1], 1e-5f)
        assertEquals(m[0], m[1], 1e-6f)
        assertNull(RostoLogica.media(emptyList()))
    }

    @Test fun limiaresConservadores() {
        assertEquals(RostoLogica.Nivel.FORTE, RostoLogica.classificar(0.56f, 3))
        assertEquals(RostoLogica.Nivel.PARECIDO, RostoLogica.classificar(0.56f, 1))   // imagem única exige 0,60
        assertEquals(RostoLogica.Nivel.FORTE, RostoLogica.classificar(0.61f, 1))
        assertEquals(RostoLogica.Nivel.PARECIDO, RostoLogica.classificar(0.46f, 2))
        assertEquals(RostoLogica.Nivel.NADA, RostoLogica.classificar(0.40f, 5))
        assertTrue(RostoLogica.precisaFundo(null))
        assertTrue(RostoLogica.precisaFundo(0.5f to 1))
        assertFalse(RostoLogica.precisaFundo(0.7f to 1))
        assertFalse(RostoLogica.precisaFundo(0.1f to 1))
    }

    @Test fun referenciasSeparamPessoasEAMediaAchaAPessoaCerta() {
        val r = Random(3); val eu = unit(r); val outro = unit(r)
        val obs = List(12) { RostoLogica.Obs(obsDe(eu, r), 0.95f, 80f) } + List(5) { RostoLogica.Obs(obsDe(outro, r), 0.9f, 60f) }
        val g = RostoLogica.agrupar(obs.shuffled(r))
        assertEquals(2, g.size)
        assertEquals(12, g[0].membros.size)   // quem aparece mais vem primeiro
        val obsEmb = obs.shuffled(Random(1))
        val grupos = RostoLogica.agrupar(obsEmb)
        val pessoa = RostoLogica.pessoa(obsEmb, grupos[0])!!
        assertTrue(RostoMat.cos(pessoa, eu) > 0.9f)
        // mesma pessoa numa foto nova: forte; 200 desconhecidos: nenhum forte
        var fortesErrados = 0
        repeat(200) { val x = RostoLogica.melhor(pessoa, listOf(RostoLogica.Face(obsDe(unit(r), r), 1)))!!; if (RostoLogica.classificar(x.first, x.second) == RostoLogica.Nivel.FORTE) fortesErrados++ }
        assertEquals(0, fortesErrados)
        var achou = 0
        repeat(50) { val x = RostoLogica.melhor(pessoa, listOf(RostoLogica.Face(obsDe(eu, r), 1)))!!; if (RostoLogica.classificar(x.first, x.second) == RostoLogica.Nivel.FORTE) achou++ }
        assertTrue("achou $achou de 50", achou >= 45)
    }

    @Test fun trilhasJuntamQuadrosDaMesmaPessoa() {
        val r = Random(5); val a = unit(r); val b = unit(r)
        val t = RostoLogica.trilhas(listOf(obsDe(a, r, 0.04f), obsDe(b, r, 0.04f), obsDe(a, r, 0.04f), obsDe(a, r, 0.04f)))
        assertEquals(2, t.size)
        assertEquals(setOf(3, 1), t.map { it.n }.toSet())
        assertTrue(RostoLogica.trilhas(emptyList()).isEmpty())
    }

    @Test fun melhorPegaOMaiorEOrdenarSepara() {
        val p = floatArrayOf(1f, 0f)
        assertNull(RostoLogica.melhor(p, emptyList()))
        val m = RostoLogica.melhor(p, listOf(RostoLogica.Face(floatArrayOf(0f, 1f), 1), RostoLogica.Face(RostoMat.normalizar(floatArrayOf(3f, 1f)), 2)))!!
        assertEquals(2, m.second); assertTrue(m.first > 0.9f)
        val (f, pa) = RostoLogica.ordenar(listOf(
            RostoLogica.Pontuado("a", 0.50f, 1), RostoLogica.Pontuado("b", 0.80f, 1), RostoLogica.Pontuado("c", 0.20f, 1),
            RostoLogica.Pontuado("d", 0.57f, 2), RostoLogica.Pontuado("e", 0.57f, 1)))
        assertEquals(listOf("b", "d"), f.map { it.item })
        assertEquals(listOf("e", "a"), pa.map { it.item })
    }

    @Test fun cacheCodificaEDecodifica() {
        val r = Random(9)
        val faces = listOf(RostoLogica.Face(unit(r), 1), RostoLogica.Face(unit(r), 4))
        val d = RostoLogica.decodificar(RostoLogica.codificar(faces))!!
        assertEquals(2, d.size); assertEquals(4, d[1].n)
        assertArrayEquals(faces[0].emb, d[0].emb, 0f)
        assertEquals(0, RostoLogica.decodificar(RostoLogica.codificar(emptyList()))!!.size)   // "sem rosto" também fica guardado
        assertNull(RostoLogica.decodificar(byteArrayOf(1, 2, 3)))
        assertNull(RostoLogica.decodificar(null))
    }

    @Test fun textoETamanhoDeFoto() {
        assertEquals("Analisando 1.240 de 5.300", RostoLogica.progresso(1240, 5300))
        assertEquals(1, RostoLogica.escolherTamanho(listOf(320, 800, 2560)))
        assertEquals(1, RostoLogica.escolherTamanho(listOf(320, 1280)))
        assertEquals(0, RostoLogica.escolherTamanho(listOf(2000, 2560)))
        assertEquals(-1, RostoLogica.escolherTamanho(emptyList()))
    }
}
