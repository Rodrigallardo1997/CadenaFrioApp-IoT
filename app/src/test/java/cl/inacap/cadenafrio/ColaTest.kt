package cl.inacap.cadenafrio

import cl.inacap.cadenafrio.data.*
import cl.inacap.cadenafrio.model.Telemetria
import org.junit.Assert.*
import org.junit.Test

class ColaTest {
    private val t = Telemetria(temperatura = 4.5, timestamp = 12345L, origen = "BT")
    private val filas = mutableListOf(1L to eventoDe(t), 2L to eventoDe(t.copy(timestamp = 12346L)))
    private val respuestas = mutableListOf<(Boolean) -> Unit>()
    private val cola = OfflineSyncBuffer({ filas.firstOrNull() },
        { id -> filas.removeAll { it.first == id } }, { _, fin -> respuestas.add(fin) })

    @Test fun reintentoConservaClaveYHora() {
        assertEquals(12345L, eventoDe(t).timestamp)
        assertEquals(eventoDe(t), eventoDe(t.copy()))
        assertNotEquals(filas[0].second.id, filas[1].second.id)
    }

    @Test fun rechazoConservaTodoYPermiteReintentar() {
        cola.sincronizar()
        respuestas.first()(false)
        assertEquals(2, filas.size)
        cola.sincronizar()
        respuestas[1](true)
        assertEquals(2L, filas.single().first)
        respuestas[2](true)
        assertTrue(filas.isEmpty())
    }

    @Test fun noDuplicaEnVueloNiBorraOtraFila() {
        repeat(3) { cola.sincronizar() }
        assertEquals(1, respuestas.size)
        respuestas[0](true)
        respuestas[0](true)
        assertEquals(2, respuestas.size)
        assertEquals(2L, filas.single().first)
    }

    @Test fun corteDuranteLoteConservaElResto() {
        cola.sincronizar()
        respuestas[0](true)
        respuestas[1](false)
        assertEquals(2L, filas.single().first)
    }
}
