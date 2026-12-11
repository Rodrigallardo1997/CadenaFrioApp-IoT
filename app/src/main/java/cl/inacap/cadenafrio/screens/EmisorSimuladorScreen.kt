package cl.inacap.cadenafrio.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cl.inacap.cadenafrio.data.FirebaseRepository
import cl.inacap.cadenafrio.model.EstadoCadenaFrio
import cl.inacap.cadenafrio.security.SeguridadIso27400
import java.util.Locale

// Simulador local aislado: permite previsualizar reglas y trama serial sin alterar Firebase ni SQLite
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EmisorSimuladorScreen(
    repo: FirebaseRepository,
    onVolver: () -> Unit
) {
    var temperatura by remember { mutableFloatStateOf(5.0f) }
    var puertaAbierta by remember { mutableStateOf(false) }

    val tempRedondeada = Math.round(temperatura * 10.0) / 10.0
    val evaluacion = EstadoCadenaFrio.evaluar(tempRedondeada, puertaAbierta)
    val cuerpoTrama = String.format(Locale.US, "T:%.1f,P:%d", tempRedondeada, if (puertaAbierta) 1 else 0)
    val checksum = SeguridadIso27400.calcularChecksumXor(cuerpoTrama)
    val tramaCompleta = "$cuerpoTrama*$checksum"

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Simulador Local Aislado") },
                navigationIcon = {
                    IconButton(onClick = onVolver) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Volver")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Modo seguro de simulacion local: esta pantalla NO escribe en Firebase ni modifica los registros reales en SQLite (${repo.registrosSqlite} reg. protegidos).",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(12.dp)
                )
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Temperatura simulada: ${String.format("%.1f °C", tempRedondeada)}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Slider(
                        value = temperatura,
                        onValueChange = { temperatura = it },
                        valueRange = -10f..20f
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Puerta abierta")
                        Switch(
                            checked = puertaAbierta,
                            onCheckedChange = { puertaAbierta = it }
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Estado calculado: ${evaluacion.etiqueta}",
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Trama serial equivalente (XOR): $tramaCompleta",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
