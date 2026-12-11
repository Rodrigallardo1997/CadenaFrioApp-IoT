package cl.inacap.cadenafrio.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import cl.inacap.cadenafrio.model.EstadoCadenaFrio
import cl.inacap.cadenafrio.model.EventoHistorial
import cl.inacap.cadenafrio.model.RolUsuario
import cl.inacap.cadenafrio.model.Telemetria
import cl.inacap.cadenafrio.security.SeguridadIso27400
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ValueEventListener

// Datos de cada usuario registrado (guardamos el salt y el hash, no la clave en texto)
data class CuentaRegistrada(
    val email: String,
    val salt: String,
    var passwordHash: String,
    val rol: RolUsuario,
    var bloqueada: Boolean = false,
    var intentosFallidos: Int = 0
)

// Clase para manejar la conexion con Firebase Auth, Realtime Database y SQLite local
class FirebaseRepository(context: Context? = null) {

    private val localDb: LocalDatabaseHelper? = context?.let { LocalDatabaseHelper(it) }
    private var auth: FirebaseAuth? = null
    private var db: FirebaseDatabase? = null

    init {
        try {
            auth = FirebaseAuth.getInstance()
            db = FirebaseDatabase.getInstance()
        } catch (e: Exception) {
            auth = null
            db = null
        }
    }

    private val refActual = db?.getReference("cadena_frio/actual")
    private val refHistorial = db?.getReference("cadena_frio/historial")
    private val refLogs = db?.getReference("cadena_frio/logs")
    private val refUsuarios = db?.getReference("cadena_frio/usuarios")

    // Cuentas de los 4 perfiles con sus hashes PBKDF2 (incluyendo ADMIN)
    private val cuentasSistema = mutableMapOf(
        "admin@inacapmail.cl" to CuentaRegistrada(
            email = "admin@inacapmail.cl",
            salt = "SALT_ADM_TI3042_2026",
            passwordHash = SeguridadIso27400.generarHashPassword("AdminFrio2026!", "SALT_ADM_TI3042_2026"),
            rol = RolUsuario.ADMIN
        ),
        "supervisor@inacapmail.cl" to CuentaRegistrada(
            email = "supervisor@inacapmail.cl",
            salt = "SALT_SUP_TI3042_2026",
            passwordHash = "86f118230a4dff0ccc0478f44fa11cf88cbae3773f3c713985d0b3283a50057f",
            rol = RolUsuario.SUPERVISOR
        ),
        "operador@inacapmail.cl" to CuentaRegistrada(
            email = "operador@inacapmail.cl",
            salt = "SALT_OPE_TI3042_2026",
            passwordHash = "e79273be2769767aef3d3fac2a0216ea27228963c0be04dbfadd0d61e1a58d48",
            rol = RolUsuario.OPERADOR
        ),
        "tecnico@inacapmail.cl" to CuentaRegistrada(
            email = "tecnico@inacapmail.cl",
            salt = "SALT_TEC_TI3042_2026",
            passwordHash = "16b0895fbcb9d2b79b667b3698204e508913e4b9f8ce46eb3c631bee533d011f",
            rol = RolUsuario.TECNICO_IOT
        )
    )

    private var emailSesionLocal: String? = null
    private var rolSesionActual: RolUsuario = RolUsuario.OPERADOR

    private var telemetriaLocal = Telemetria(timestamp = 0L, origen = "Sin lecturas", estado = "SIN DATOS")
    private val historialLocal = mutableListOf<EventoHistorial>()

    private val observadoresActualLocal = mutableMapOf<ValueEventListener, (Telemetria) -> Unit>()
    private val observadoresHistorialLocal = mutableMapOf<ValueEventListener, (List<EventoHistorial>) -> Unit>()

    fun usuarioActualEmail(): String? = emailSesionLocal ?: auth?.currentUser?.email

    fun rolActual(): RolUsuario = rolSesionActual

    fun estaAutenticado(): Boolean = emailSesionLocal != null

    fun cerrarSesion() {
        try {
            auth?.signOut()
        } catch (e: Exception) {
            // Ignorar si no habia sesion en Firebase
        }
        emailSesionLocal = null
    }

    fun iniciarSesion(
        email: String,
        password: String,
        onExito: (RolUsuario) -> Unit,
        onError: (String) -> Unit
    ) {
        val errorFormato = SeguridadIso27400.validarFormatoCredenciales(email, password)
        if (errorFormato != null) {
            onError(errorFormato)
            return
        }

        val correoLimpio = email.trim().lowercase()
        val cuentaLocal = cuentasSistema[correoLimpio]

        if (cuentaLocal != null) {
            if (cuentaLocal.bloqueada) {
                onError("Cuenta ${cuentaLocal.email} bloqueada permanentemente tras 3 intentos fallidos. Solicita desbloqueo a un ADMIN.")
                return
            }

            val coincideHash = SeguridadIso27400.verificarPasswordHash(
                passwordIngresada = password,
                salt = cuentaLocal.salt,
                hashEsperado = cuentaLocal.passwordHash
            )
            if (!coincideHash) {
                cuentaLocal.intentosFallidos++
                if (cuentaLocal.intentosFallidos >= SeguridadIso27400.MAX_INTENTOS_LOGIN) {
                    cuentaLocal.bloqueada = true
                    sincronizarEstadoCuenta(cuentaLocal)
                    onError("Cuenta ${cuentaLocal.email} bloqueada permanentemente tras 3 intentos fallidos. Solo un ADMIN puede desbloquearla.")
                } else {
                    val restantes = SeguridadIso27400.MAX_INTENTOS_LOGIN - cuentaLocal.intentosFallidos
                    onError("Contrasena incorrecta para ${cuentaLocal.email} (Intento ${cuentaLocal.intentosFallidos}/3 - Quedan $restantes intento(s)).")
                }
                return
            }

            cuentaLocal.intentosFallidos = 0
            SeguridadIso27400.reiniciarIntentosLogin()
            emailSesionLocal = cuentaLocal.email
            rolSesionActual = cuentaLocal.rol

            try {
                auth?.signInWithEmailAndPassword(correoLimpio, password)?.addOnSuccessListener { res ->
                    if (res.user != null) sincronizar()
                }
            } catch (e: Exception) {
                // Continua con la sesion validada
            }
            onExito(cuentaLocal.rol)
            return
        }

        val firebaseAuth = auth
        if (firebaseAuth == null) {
            val msgFallo = SeguridadIso27400.registrarFalloCredenciales("Usuario no registrado")
            onError(msgFallo)
            return
        }

        firebaseAuth.signInWithEmailAndPassword(correoLimpio, password)
            .addOnSuccessListener { res ->
                SeguridadIso27400.reiniciarIntentosLogin()
                val uid = res.user?.uid
                val perfil = uid?.let { refUsuarios?.child(it)?.child("rol") }
                if (perfil == null) {
                    firebaseAuth.signOut()
                    onError("No se pudo verificar el perfil.")
                    return@addOnSuccessListener
                }
                perfil.get().addOnCompleteListener { tarea ->
                    val nombre = if (tarea.isSuccessful) tarea.result.value as? String else null
                    val rol = RolUsuario.desdePerfil(nombre)
                    if (rol == null || firebaseAuth.currentUser?.uid != uid) {
                        if (firebaseAuth.currentUser?.uid == uid) firebaseAuth.signOut()
                        onError("Se necesita un perfil autorizado en Firebase.")
                    } else {
                        emailSesionLocal = correoLimpio
                        rolSesionActual = rol
                        sincronizar()
                        onExito(rol)
                    }
                }
            }
            .addOnFailureListener {
                val msgFallo = SeguridadIso27400.registrarFalloCredenciales(
                    "Correo no registrado o contrasena invalida"
                )
                onError(msgFallo)
            }
    }

    fun cambiarPasswordUsuarioActual(
        passwordActual: String,
        nuevaPassword: String,
        confirmarPassword: String,
        onExito: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val correo = usuarioActualEmail()?.lowercase()
        if (correo == null) {
            onError("No hay una sesion activa.")
            return
        }
        val errorNueva = SeguridadIso27400.validarNuevaPassword(nuevaPassword, confirmarPassword)
        if (errorNueva != null) {
            onError(errorNueva)
            return
        }

        val cuenta = cuentasSistema[correo]
        if (cuenta != null) {
            val actualCorrecta = SeguridadIso27400.verificarPasswordHash(
                passwordIngresada = passwordActual,
                salt = cuenta.salt,
                hashEsperado = cuenta.passwordHash
            )
            if (!actualCorrecta) {
                onError("La contrasena actual no es correcta.")
                return
            }
            if (passwordActual == nuevaPassword) {
                onError("La nueva contrasena debe ser distinta a la actual.")
                return
            }
            cuenta.passwordHash = SeguridadIso27400.generarHashPassword(nuevaPassword, cuenta.salt)
        }

        try {
            auth?.currentUser?.updatePassword(nuevaPassword)
        } catch (e: Exception) {
            // Se mantiene actualizado el hash local
        }
        onExito("Contrasena actualizada correctamente para $correo.")
    }

    fun observarTelemetriaActual(onCambio: (Telemetria) -> Unit): ValueEventListener {
        onCambio(telemetriaLocal)

        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val telemetria = snapshot.getValue(Telemetria::class.java)
                if (telemetria != null &&
                    telemetria.timestamp > 0L &&
                    SeguridadIso27400.esTemperaturaPlausible(telemetria.temperatura)
                ) {
                    telemetriaLocal = telemetria
                    try { localDb?.guardarUltimaTelemetria(telemetria) } catch (_: Exception) {}
                    onCambio(telemetria)
                }
            }

            override fun onCancelled(error: DatabaseError) {}
        }
        observadoresActualLocal[listener] = onCambio
        try {
            refActual?.addValueEventListener(listener)
        } catch (e: Exception) {}
        return listener
    }

    fun removerObservadorActual(listener: ValueEventListener) {
        observadoresActualLocal.remove(listener)
        try {
            refActual?.removeEventListener(listener)
        } catch (e: Exception) {}
    }

    fun observarHistorial(onCambio: (List<EventoHistorial>) -> Unit): ValueEventListener {
        onCambio(historialLocal.sortedByDescending { it.timestamp })

        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val lista = mutableListOf<EventoHistorial>()
                for (hijo in snapshot.children) {
                    val item = hijo.getValue(EventoHistorial::class.java)
                    if (item != null && item.timestamp > 0L) {
                        lista.add(item.copy(id = hijo.key ?: ""))
                    }
                }
                if (lista.isNotEmpty()) {
                    val combinada = (lista + historialLocal).distinctBy { it.id }.sortedByDescending { it.timestamp }.take(100)
                    historialLocal.clear()
                    historialLocal.addAll(combinada)
                    try { localDb?.guardarLote(lista) } catch (_: Exception) {}
                    registrosSqlite = contarRegistrosSqlite()
                    onCambio(combinada)
                }
            }

            override fun onCancelled(error: DatabaseError) {}
        }
        observadoresHistorialLocal[listener] = onCambio
        try {
            refHistorial?.limitToLast(50)?.addValueEventListener(listener)
        } catch (e: Exception) {}
        return listener
    }

    fun removerObservadorHistorial(listener: ValueEventListener) {
        observadoresHistorialLocal.remove(listener)
        try {
            refHistorial?.removeEventListener(listener)
        } catch (e: Exception) {}
    }

    fun enviarComandoActuador(comando: String, onResultado: (Boolean, String) -> Unit) {
        if (!estaAutenticado()) {
            onResultado(false, "Debes iniciar sesion primero.")
            return
        }
        if (!SeguridadIso27400.esComandoValido(comando)) {
            onResultado(false, "Comando no permitido.")
            return
        }
        if (!SeguridadIso27400.tienePermisoComando(rolSesionActual, comando)) {
            onResultado(
                false,
                "El rol ${rolSesionActual.etiqueta} no tiene permiso para enviar $comando."
            )
            return
        }
        val errorRateLimit = SeguridadIso27400.verificarRateLimitComando()
        if (errorRateLimit != null) {
            onResultado(false, errorRateLimit)
            return
        }

        val ahora = System.currentTimeMillis()
        val autor = rolSesionActual.etiqueta
        val raiz = db?.getReference("cadena_frio")
        val id = refLogs?.push()?.key
        if (!conectado || raiz == null || id == null || auth?.currentUser?.email?.equals(emailSesionLocal, true) != true) {
            onResultado(false, "Sin sesion conectada a Firebase. Orden no enviada.")
            return
        }
        val cambios = mapOf<String, Any>(
            "actual/comandoActivo" to comando,
            "actual/ultimoOperadorComando" to autor,
            "logs/$id" to mapOf("tipo" to "COMANDO_APP", "detalle" to comando,
                "origen" to rolSesionActual.name, "timestamp" to ahora)
        )
        raiz.updateChildren(cambios).addOnCompleteListener {
            if (it.isSuccessful) onResultado(true, "Guardado en Firebase ($comando). No confirma ejecucion fisica en el Arduino Uno.")
            else onResultado(false, "Firebase rechazo la orden o fallo la conexion.")
        }
    }

    fun publicarTelemetria(
        temp: Double,
        puertaAbierta: Boolean,
        origen: String,
        onResultado: (Boolean) -> Unit
    ) {
        if (origen.contains("Emisor", ignoreCase = true) || origen.contains("Simulador", ignoreCase = true)) {
            onResultado(false)
            return
        }
        if (!estaAutenticado() || !SeguridadIso27400.tienePermisoPublicarTelemetria(rolSesionActual)) {
            onResultado(false)
            return
        }
        if (!SeguridadIso27400.esTemperaturaPlausible(temp)) {
            onResultado(false)
            return
        }

        val ahora = System.currentTimeMillis()
        val estadoEval = EstadoCadenaFrio.evaluar(temp, puertaAbierta)
        val firma = SeguridadIso27400.generarFirmaIntegridad(temp, puertaAbierta, ahora)

        val nuevaTelemetria = Telemetria(
            temperatura = temp,
            puertaAbierta = puertaAbierta,
            estado = estadoEval.etiqueta,
            comandoActivo = telemetriaLocal.comandoActivo,
            origen = "$origen (${rolSesionActual.etiqueta})",
            timestamp = ahora,
            firmaIntegridad = firma,
            ultimoOperadorComando = telemetriaLocal.ultimoOperadorComando
        )

        telemetriaLocal = nuevaTelemetria
        val eventoLocal = EventoHistorial(
            id = "evt-$ahora",
            temperatura = temp,
            puertaAbierta = puertaAbierta,
            estado = estadoEval.etiqueta,
            origen = "$origen (${rolSesionActual.etiqueta})",
            timestamp = ahora
        )
        historialLocal.add(0, eventoLocal)
        try {
            localDb?.guardarUltimaTelemetria(nuevaTelemetria)
            localDb?.guardarEventoHistorial(eventoLocal)
            registrosSqlite = contarRegistrosSqlite()
        } catch (_: Exception) {}
        observadoresActualLocal.values.toList().forEach { obs ->
            obs(telemetriaLocal)
        }
        observadoresHistorialLocal.values.toList().forEach { obs ->
            obs(historialLocal.sortedByDescending { ev -> ev.timestamp })
        }
        val raiz = db?.getReference("cadena_frio")
        if (raiz == null || !conectado) {
            onResultado(false)
            return
        }
        raiz.updateChildren(mapOf(
            "actual/temperatura" to temp, "actual/puertaAbierta" to puertaAbierta,
            "actual/estado" to nuevaTelemetria.estado, "actual/origen" to nuevaTelemetria.origen,
            "actual/timestamp" to ahora, "actual/firmaIntegridad" to firma,
            "historial/" + eventoLocal.id to eventoLocal
        )).addOnCompleteListener { onResultado(it.isSuccessful) }
    }

    // Envia correo oficial de recuperacion de contrasena mediante Firebase Auth
    fun enviarCorreoRecuperacion(
        email: String,
        onExito: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val correoLimpio = email.trim()
        if (correoLimpio.isEmpty() || !correoLimpio.contains("@")) {
            onError("Ingresa un correo valido para recuperar tu contrasena.")
            return
        }
        val firebaseAuth = auth
        if (firebaseAuth == null) {
            onError("Servicio de autenticacion no disponible.")
            return
        }
        firebaseAuth.sendPasswordResetEmail(correoLimpio)
            .addOnSuccessListener {
                onExito("Se envio un enlace de recuperacion a $correoLimpio.")
            }
            .addOnFailureListener { err ->
                onError(err.localizedMessage ?: "No se pudo enviar el correo de recuperacion.")
            }
    }

    // --- Gestion de usuarios exclusiva para rol ADMIN ---
    fun listarCuentas(): List<CuentaRegistrada> {
        return cuentasSistema.values.sortedBy { it.rol.ordinal }
    }

    fun crearUsuarioPorAdmin(
        email: String,
        password: String,
        confirmarPassword: String,
        rol: RolUsuario,
        onExito: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (!rolSesionActual.puedeGestionarUsuarios) {
            onError("Solo un usuario ADMIN puede crear cuentas nuevas.")
            return
        }
        val correo = email.trim().lowercase()
        if (!correo.contains("@") || !correo.contains(".")) {
            onError("Ingresa un correo institucional valido.")
            return
        }
        if (cuentasSistema.containsKey(correo)) {
            onError("Ya existe una cuenta registrada con el correo $correo.")
            return
        }
        val errorPass = SeguridadIso27400.validarNuevaPassword(password, confirmarPassword)
        if (errorPass != null) {
            onError(errorPass)
            return
        }

        val salt = "SALT_${correo.substringBefore("@").uppercase()}_${System.currentTimeMillis() % 10000}"
        val hash = SeguridadIso27400.generarHashPassword(password, salt)
        val nuevaCuenta = CuentaRegistrada(
            email = correo,
            salt = salt,
            passwordHash = hash,
            rol = rol,
            bloqueada = false,
            intentosFallidos = 0
        )
        cuentasSistema[correo] = nuevaCuenta
        sincronizarEstadoCuenta(nuevaCuenta)
        onExito("Usuario $correo creado con rol ${rol.etiqueta}.")
    }

    fun desbloquearUsuarioPorAdmin(
        email: String,
        onResultado: (Boolean, String) -> Unit
    ) {
        if (!rolSesionActual.puedeGestionarUsuarios) {
            onResultado(false, "Solo un ADMIN puede desbloquear cuentas.")
            return
        }
        val cuenta = cuentasSistema[email.trim().lowercase()]
        if (cuenta == null) {
            onResultado(false, "Cuenta no encontrada.")
            return
        }
        cuenta.bloqueada = false
        cuenta.intentosFallidos = 0
        sincronizarEstadoCuenta(cuenta)
        onResultado(true, "Cuenta ${cuenta.email} desbloqueada correctamente.")
    }

    private fun sincronizarEstadoCuenta(cuenta: CuentaRegistrada) {
        try {
            val claveSegura = cuenta.email.replace(".", "_").replace("@", "_at_")
            val datos = mapOf(
                "email" to cuenta.email,
                "rol" to cuenta.rol.etiqueta,
                "bloqueada" to cuenta.bloqueada,
                "intentosFallidos" to cuenta.intentosFallidos,
                "actualizadoEn" to System.currentTimeMillis()
            )
            refUsuarios?.child("directorio")?.child(claveSegura)?.setValue(datos)
        } catch (e: Exception) {}
    }

    // Sincroniza en tiempo real bloqueos y desbloqueos administrativos desde Firebase
    private fun iniciarObservadorDirectorioCuentas() {
        try {
            refUsuarios?.child("directorio")?.addValueEventListener(object : ValueEventListener {
                override fun onDataChange(snapshot: DataSnapshot) {
                    for (hijo in snapshot.children) {
                        val emailRemoto = hijo.child("email").getValue(String::class.java)?.trim()?.lowercase() ?: continue
                        val bloqueadaRemota = hijo.child("bloqueada").getValue(Boolean::class.java) ?: false
                        val intentosRemotos = hijo.child("intentosFallidos").getValue(Int::class.java) ?: 0
                        val cuenta = cuentasSistema[emailRemoto]
                        if (cuenta != null) {
                            cuenta.bloqueada = bloqueadaRemota
                            cuenta.intentosFallidos = intentosRemotos
                        }
                    }
                }

                override fun onCancelled(error: DatabaseError) {}
            })
        } catch (e: Exception) {}
    }

    var pendientes by androidx.compose.runtime.mutableIntStateOf(0)
        private set
    var registrosSqlite by androidx.compose.runtime.mutableIntStateOf(0)
        private set
    var conectadoFirebase by androidx.compose.runtime.mutableStateOf(false)
        private set
    private var conectado: Boolean
        get() = conectadoFirebase
        set(value) { conectadoFirebase = value }
    private val cola = OfflineSyncBuffer(
        siguiente = {
            if (conectado && estaAutenticado() && auth?.currentUser?.email?.equals(emailSesionLocal, true) == true &&
                SeguridadIso27400.tienePermisoPublicarTelemetria(rolSesionActual)) localDb?.siguiente() else null
        },
        confirmar = { id ->
            localDb?.confirmar(id)
            pendientes = localDb?.contarPendientesSync() ?: 0
        },
        enviar = { ev, fin ->
            val destino = refHistorial?.child(ev.id)
            if (destino == null) fin(false)
            else destino.setValue(ev).addOnCompleteListener { fin(it.isSuccessful) }
        }
    )
    private val conexion = object : ValueEventListener {
        override fun onDataChange(snapshot: DataSnapshot) {
            conectado = snapshot.value == true
            if (conectado) sincronizar()
        }
        override fun onCancelled(error: DatabaseError) { conectado = false }
    }
    fun iniciarSync() { db?.getReference(".info/connected")?.addValueEventListener(conexion) }
    fun detenerSync() {
        db?.getReference(".info/connected")?.removeEventListener(conexion)
        conectado = false
    }
    fun sincronizar() = cola.sincronizar()

    fun recibirBluetooth(t: Telemetria): Boolean {
        val base = localDb ?: return false
        if (!estaAutenticado() || !SeguridadIso27400.tienePermisoPublicarTelemetria(rolSesionActual) ||
            !SeguridadIso27400.esTemperaturaPlausible(t.temperatura)) return false
        try {
            base.encolar(t)
            pendientes = base.contarPendientesSync()
        } catch (_: android.database.SQLException) { return false }
        telemetriaLocal = t
        val evento = eventoDe(t)
        historialLocal.removeAll { it.id == evento.id }
        historialLocal.add(0, evento)
        while (historialLocal.size > 100) historialLocal.removeAt(historialLocal.lastIndex)
        registrosSqlite = contarRegistrosSqlite()
        observadoresActualLocal.values.toList().forEach { it(t) }
        observadoresHistorialLocal.values.toList().forEach { it(historialLocal.toList()) }
        // El reenvio de pendientes solo escribe historial. No modifica ordenes ni actuadores.
        if (conectado && auth?.currentUser?.email?.equals(emailSesionLocal, true) == true) {
            refActual?.updateChildren(mapOf("temperatura" to t.temperatura, "puertaAbierta" to t.puertaAbierta,
                "estado" to t.estado, "origen" to t.origen, "timestamp" to t.timestamp,
                "firmaIntegridad" to t.firmaIntegridad))
        }
        sincronizar()
        return true
    }

    fun contarRegistrosSqlite(): Int {
        return try { localDb?.obtenerHistorial(100)?.size ?: historialLocal.size } catch (_: Exception) { historialLocal.size }
    }

    init {
        // Restaura datos retenidos en SQLite local al abrir la APK (incluso sin red)
        try {
            if (context != null) localDb?.importarColaAnterior(context)
            pendientes = localDb?.contarPendientesSync() ?: 0
            localDb?.obtenerUltimaTelemetria()?.let { telemetriaLocal = it }
            val histGuardado = localDb?.obtenerHistorial(50).orEmpty()
            if (histGuardado.isNotEmpty()) {
                historialLocal.clear()
                historialLocal.addAll(histGuardado)
            }
            registrosSqlite = contarRegistrosSqlite()
        } catch (_: Exception) {}
        iniciarObservadorDirectorioCuentas()
    }
}
