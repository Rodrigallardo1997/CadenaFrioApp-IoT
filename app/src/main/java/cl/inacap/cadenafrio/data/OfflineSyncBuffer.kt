package cl.inacap.cadenafrio.data

import cl.inacap.cadenafrio.model.EstadoCadenaFrio
import cl.inacap.cadenafrio.model.EventoHistorial
import cl.inacap.cadenafrio.model.Telemetria
import java.util.UUID

internal fun eventoDe(t: Telemetria): EventoHistorial {
    val clave = listOf(t.origen, t.timestamp, t.temperatura, t.puertaAbierta).joinToString("|")
    val id = UUID.nameUUIDFromBytes(clave.toByteArray(Charsets.UTF_8)).toString()
    return EventoHistorial(id, t.temperatura, t.puertaAbierta,
        EstadoCadenaFrio.evaluar(t.temperatura, t.puertaAbierta).etiqueta, t.origen, t.timestamp)
}

// Una fila en vuelo. Un rechazo detiene el lote sin borrar la fila ni las posteriores.
internal class OfflineSyncBuffer(
    private val siguiente: () -> Pair<Long, EventoHistorial>?,
    private val confirmar: (Long) -> Unit,
    private val enviar: (EventoHistorial, (Boolean) -> Unit) -> Unit
) {
    private var ocupado = false

    fun sincronizar() {
        if (ocupado) return
        val (fila, evento) = siguiente() ?: return
        ocupado = true
        var respondido = false
        enviar(evento) { ok ->
            if (!respondido) {
                respondido = true
                ocupado = false
                if (ok) {
                    confirmar(fila)
                    sincronizar()
                }
            }
        }
    }
}
