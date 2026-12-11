package cl.inacap.cadenafrio.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import cl.inacap.cadenafrio.model.EventoHistorial
import cl.inacap.cadenafrio.model.Telemetria

/**
 * Base de datos local SQLite (cadena_frio_local.db) para retener datos
 * cuando la APK se cierra, esta desactivada o pierde conexion a Internet.
 * Tablas:
 *  - ultima_telemetria: persiste el ultimo estado valido del nodo IoT.
 *  - historial_local: almacena historial offline consultable en HistorialScreen.
 *  - cola_pendiente: retiene lecturas/logs pendientes de sincronizar a Firebase.
 */
class LocalDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "cadena_frio_local.db"
        private const val DB_VERSION = 1

        private const val TBL_ULTIMA = "ultima_telemetria"
        private const val TBL_HISTORIAL = "historial_local"
        private const val TBL_COLA = "cola_pendiente"
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TBL_ULTIMA (
                id INTEGER PRIMARY KEY,
                temperatura REAL NOT NULL,
                puerta_abierta INTEGER NOT NULL,
                puerta_actuador_abierta INTEGER NOT NULL,
                ventilador_activo INTEGER NOT NULL,
                modo_ventilador TEXT NOT NULL,
                estado TEXT NOT NULL,
                comando_activo TEXT NOT NULL,
                origen TEXT NOT NULL,
                timestamp INTEGER NOT NULL,
                firma_integridad TEXT NOT NULL,
                ultimo_operador TEXT NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE $TBL_HISTORIAL (
                id TEXT PRIMARY KEY,
                temperatura REAL NOT NULL,
                puerta_abierta INTEGER NOT NULL,
                estado TEXT NOT NULL,
                origen TEXT NOT NULL,
                timestamp INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE $TBL_COLA (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                temperatura REAL NOT NULL,
                puerta_abierta INTEGER NOT NULL,
                origen TEXT NOT NULL,
                timestamp INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Se requiere una migracion sin perdida de datos: $oldVersion -> $newVersion")
    }

    @Synchronized
    fun guardarUltimaTelemetria(t: Telemetria) {
        val values = ContentValues().apply {
            put("id", 1)
            put("temperatura", t.temperatura)
            put("puerta_abierta", if (t.puertaAbierta) 1 else 0)
            put("puerta_actuador_abierta", if (t.puertaActuadorAbierta) 1 else 0)
            put("ventilador_activo", if (t.ventiladorActivo) 1 else 0)
            put("modo_ventilador", t.modoVentilador)
            put("estado", t.estado)
            put("comando_activo", t.comandoActivo)
            put("origen", t.origen)
            put("timestamp", t.timestamp)
            put("firma_integridad", t.firmaIntegridad)
            put("ultimo_operador", t.ultimoOperadorComando)
        }
        writableDatabase.insertWithOnConflict(TBL_ULTIMA, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun obtenerUltimaTelemetria(): Telemetria? {
        readableDatabase.rawQuery("SELECT * FROM $TBL_ULTIMA WHERE id = 1", null).use { c ->
            if (!c.moveToFirst()) return null
            return Telemetria(
                temperatura = c.getDouble(c.getColumnIndexOrThrow("temperatura")),
                puertaAbierta = c.getInt(c.getColumnIndexOrThrow("puerta_abierta")) == 1,
                puertaActuadorAbierta = c.getInt(c.getColumnIndexOrThrow("puerta_actuador_abierta")) == 1,
                ventiladorActivo = c.getInt(c.getColumnIndexOrThrow("ventilador_activo")) == 1,
                modoVentilador = c.getString(c.getColumnIndexOrThrow("modo_ventilador")),
                estado = c.getString(c.getColumnIndexOrThrow("estado")),
                comandoActivo = c.getString(c.getColumnIndexOrThrow("comando_activo")),
                origen = c.getString(c.getColumnIndexOrThrow("origen")),
                timestamp = c.getLong(c.getColumnIndexOrThrow("timestamp")),
                firmaIntegridad = c.getString(c.getColumnIndexOrThrow("firma_integridad")),
                ultimoOperadorComando = c.getString(c.getColumnIndexOrThrow("ultimo_operador"))
            )
        }
    }

    @Synchronized
    fun guardarEventoHistorial(ev: EventoHistorial) {
        val idSeguro = ev.id.ifBlank { "evt-${ev.timestamp}" }
        val values = ContentValues().apply {
            put("id", idSeguro)
            put("temperatura", ev.temperatura)
            put("puerta_abierta", if (ev.puertaAbierta) 1 else 0)
            put("estado", ev.estado)
            put("origen", ev.origen)
            put("timestamp", ev.timestamp)
        }
        writableDatabase.insertWithOnConflict(TBL_HISTORIAL, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        // Mantener los ultimos 100 registros locales para optimizar almacenamiento
        writableDatabase.execSQL(
            "DELETE FROM $TBL_HISTORIAL WHERE id NOT IN (SELECT id FROM $TBL_HISTORIAL ORDER BY timestamp DESC LIMIT 100)"
        )
    }

    @Synchronized
    fun obtenerHistorial(limite: Int = 50): List<EventoHistorial> {
        val lista = mutableListOf<EventoHistorial>()
        readableDatabase.rawQuery(
            "SELECT * FROM $TBL_HISTORIAL ORDER BY timestamp DESC LIMIT ?",
            arrayOf(limite.toString())
        ).use { c ->
            while (c.moveToNext()) {
                lista.add(
                    EventoHistorial(
                        id = c.getString(c.getColumnIndexOrThrow("id")),
                        temperatura = c.getDouble(c.getColumnIndexOrThrow("temperatura")),
                        puertaAbierta = c.getInt(c.getColumnIndexOrThrow("puerta_abierta")) == 1,
                        estado = c.getString(c.getColumnIndexOrThrow("estado")),
                        origen = c.getString(c.getColumnIndexOrThrow("origen")),
                        timestamp = c.getLong(c.getColumnIndexOrThrow("timestamp"))
                    )
                )
            }
        }
        return lista
    }

    @Synchronized
    fun encolar(t: Telemetria, actualizar: Boolean = true) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val args = arrayOf(t.origen, t.timestamp.toString(), t.temperatura.toString(),
                if (t.puertaAbierta) "1" else "0")
            val existe = db.rawQuery("SELECT 1 FROM $TBL_COLA WHERE origen=? AND timestamp=? AND temperatura=? AND puerta_abierta=? LIMIT 1", args).use { it.moveToFirst() }
            if (!existe) db.insertOrThrow(TBL_COLA, null, ContentValues().apply {
                put("temperatura", t.temperatura)
                put("puerta_abierta", if (t.puertaAbierta) 1 else 0)
                put("origen", t.origen)
                put("timestamp", t.timestamp)
            })
            if (actualizar) guardarUltimaTelemetria(t)
            guardarEventoHistorial(eventoDe(t))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun guardarLote(eventos: List<EventoHistorial>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            eventos.forEach { guardarEventoHistorial(it) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun contarPendientesSync(): Int =
        android.database.DatabaseUtils.queryNumEntries(readableDatabase, TBL_COLA).toInt()

    internal fun siguiente(): Pair<Long, EventoHistorial>? =
        readableDatabase.rawQuery("SELECT id,temperatura,puerta_abierta,origen,timestamp FROM $TBL_COLA ORDER BY id LIMIT 1", null).use {
            if (!it.moveToFirst()) null else it.getLong(0) to eventoDe(Telemetria(
                temperatura = it.getDouble(1), puertaAbierta = it.getInt(2) == 1,
                origen = it.getString(3), timestamp = it.getLong(4)))
        }

    fun confirmar(id: Long) {
        writableDatabase.delete(TBL_COLA, "id=?", arrayOf(id.toString()))
    }

    fun importarColaAnterior(context: Context) {
        val prefs = context.getSharedPreferences("cadenafrio_offline_buffer", Context.MODE_PRIVATE)
        val clave = "lecturas_pendientes"
        val pendientes = prefs.getString(clave, null) ?: return
        val invalidos = pendientes.lines().filter { linea ->
            val p = linea.split('|')
            val temp = p.getOrNull(0)?.toDoubleOrNull()
            val puerta = p.getOrNull(1)?.toBooleanStrictOrNull()
            val ts = p.getOrNull(3)?.toLongOrNull()
            if (p.size != 4 || temp == null || !temp.isFinite() || puerta == null || ts == null) true
            else {
                encolar(Telemetria(temperatura = temp, puertaAbierta = puerta, origen = p[2], timestamp = ts), false)
                false
            }
        }
        prefs.edit().apply {
            if (invalidos.isEmpty()) remove(clave) else putString(clave, invalidos.joinToString("\n"))
        }.apply()
    }
}
