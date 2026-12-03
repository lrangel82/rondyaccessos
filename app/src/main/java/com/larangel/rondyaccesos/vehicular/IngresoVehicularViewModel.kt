package com.larangel.rondyaccesos.vehicular

import android.app.AlertDialog
import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.larangel.rondyaccesos.RondyApplication
import com.larangel.rondyaccesos.common.ConmutadorManager
import com.larangel.rondyaccesos.common.DahuaANPRListener
import com.larangel.rondyaccesos.common.DoorController
import com.larangel.rondyaccesos.common.UCMCallManager
import com.larangel.rondyaccesos.models.*
import com.larangel.rondyaccesos.models.CaptureStep
import com.larangel.rondyaccesos.models.network.BotCasetaApiService
import com.larangel.rondyaccesos.models.network.ValidarVisitaIVRRequest
import com.larangel.rondyaccesos.models.network.ValidarVisitaRequest
import com.larangel.rondyaccesos.models.network.WhatsappAuthStatus
import com.larangel.rondyaccesos.utils.CloudStorageManager
import com.larangel.rondyaccesos.utils.GeminiVoiceAssistant
import com.larangel.rondyaccesos.utils.WhatsAppNotificationManager
import com.larangel.rondyaccesos.utils.esDenegado
import com.larangel.rondyaccesos.utils.extraerPlaca
import com.larangel.rondyaccesos.utils.telefonoParaTwilio
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Credentials
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.Instant
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class IngresoVehicularViewModel(
                                application: Application,
                                private val dataRaw: DataRawRondin,
                                private val geminiVoiceAssistant: GeminiVoiceAssistant,
                                private val apiService: BotCasetaApiService,
                                private val mySettings: MySettings
) : AndroidViewModel(application) {

    // Propiedad para identificar el modo
    val esModoSalida = mySettings.getString("MODO_OPERACION", "INGRESO") == "SALIDA"
    private lateinit var doorController: DoorController // Nueva instancia centralizada

    private val _uiState = MutableStateFlow(IngresoVehicularUiState())
    val uiState: StateFlow<IngresoVehicularUiState> = _uiState.asStateFlow()

    private val TIMEOUT_INACTIVIDAD_TOTAL = 60 // 1 minuto para el Splash
    private val TIMEOUT_RESET_ESTANDAR = 30    // 30 segundos para resetear paso actual

    private val networkManager = getApplication<RondyApplication>().networkManager
    private val guardarMutex = Mutex()
    private var timerJob: Job? = null

    private val _whatsappStatus = MutableStateFlow<WhatsappAuthStatus>(WhatsappAuthStatus.Idle)
    val whatsappStatus: StateFlow<WhatsappAuthStatus> = _whatsappStatus.asStateFlow()
    private var whatsappPollingJob: Job? = null


    var listadoMotivosPredefinidos: List<TipoAccesos> = emptyList()
    var todosLosDomiciliosCache: MutableMap<String, List<String>> = mutableMapOf() //List<List<Any>> = emptyList() // calle, numero, clave
    var registroVehicularlLast7Days: List<List<Any>> = emptyList()

    // Control parameters loaded dynamically from your S3 configuration
    var urlCamaraPlacasRtsp: String = "rtsp://foo:foo@172.16.1.67:554/stream2"
    var urlCamaraQrRtspFallback: String = ""
    var usarCamaraLocalParaQr: Boolean = true

    // State flows to toggle the hardware reconfiguration screens on connection drops
    private val _camaraPlacaFalla = MutableStateFlow(false)
    val camaraPlacaFalla: StateFlow<Boolean> = _camaraPlacaFalla.asStateFlow()

    private val _camaraQrFalla = MutableStateFlow(false)
    val camaraQrFalla: StateFlow<Boolean> = _camaraQrFalla.asStateFlow()

    private var urlFoto1: String=""
    private var urlFoto2: String=""

    // Flag controlling the activation of the OCR processing task loop
    private val _vlcStreamActive = MutableStateFlow(false)
    val vlcStreamActive: StateFlow<Boolean> = _vlcStreamActive.asStateFlow()

    private var qrCooldownActivo = false

    // ==========================================
    // VARIABLES DE CONTROL DE CONCURRENCIA (Nivel Clase)
    // ==========================================
    private var orquestadorJob: Job? = null
    private val flujoResuelto = AtomicBoolean(false)
    private val flujoSocketCasetaDisparado = AtomicBoolean(false)
    private val flujoWhatsAppDisparado = AtomicBoolean(false)
    private val flujoIVRDisparado = AtomicBoolean(false)
    private var subtitulosJob: Job? = null


    init {
        cargarConfiguracionesIniciales()
        reiniciarAsistenteCompleto()
    }

    // ==========================================
    // ANPR Dahua Listener & Cola de Placas
    // ==========================================
    private var dahuaANPRListener: DahuaANPRListener? = null
    private val hayPlacasEnColaDeEspera = mutableListOf<String>()
    private val ultimasPlacasGuardadas = mutableSetOf<String>()
    private var ultimaPlacaAnprDetectada = ""
    private var runningAnprDetectadoPlaca = false

    private val _colaPlacasState = MutableStateFlow<List<String>>(emptyList())
    val colaPlacasState: StateFlow<List<String>> = _colaPlacasState.asStateFlow()
    fun initLectorANPR() {
        try {
            dahuaANPRListener?.stop()
            dahuaANPRListener = null

            val cameraIp = mySettings.getString("DAHUA_IP", "")
            val user = mySettings.getString("DAHUA_USER", "admin")
            val pass = mySettings.getString("DAHUA_PASS", "")

            if (cameraIp.isBlank() || cameraIp.length <= 7) {
                Log.w("ANPR", "IP de cámara ANPR no configurada.")
                return
            }

            Log.i("ANPR", "Inicializando DahuaANPRListener para IP: $cameraIp")
            dahuaANPRListener = DahuaANPRListener(cameraIp, user, pass) { placa ->
                sedetectoPlacaAnpr(placa)
            }
            dahuaANPRListener?.start(viewModelScope)
        } catch (e: Exception) {
            Log.e("ANPR", "Error al inicializar ANPR: ${e.message}")
        }
    }
    fun stopLectorANPR() {
        try {
            dahuaANPRListener?.stop()
            dahuaANPRListener = null
        } catch (e: Exception) {
            Log.e("ANPR", "Error al detener ANPR: ${e.message}")
        }
    }
    private fun sedetectoPlacaAnpr(placa: String) {
        if (!runningAnprDetectadoPlaca && !guardarMutex.isLocked) {
            val placaSanitizada = placa.extraerPlaca()
            if (placaSanitizada != null && placaSanitizada.isNotBlank() && placaSanitizada !in ultimasPlacasGuardadas) {
                viewModelScope.launch(Dispatchers.Main) {
                    val currentState = _uiState.value
                    if (currentState.currentStep == CaptureStep.CAPTURA_PLACA) {
                        if (currentState.placaInput.isBlank() && hayPlacasEnColaDeEspera.isEmpty()) {
                            ultimaPlacaAnprDetectada = placaSanitizada
                            runningAnprDetectadoPlaca = true
                            _uiState.update { it.copy(placaInput = placaSanitizada) }
                            runningAnprDetectadoPlaca = false
                            guardarPlacaYSolicitarAutorizacion(placaSanitizada)
                        } else if (placaSanitizada !in hayPlacasEnColaDeEspera && placaSanitizada != currentState.placaInput) {
                            if (hayPlacasEnColaDeEspera.size >= 5) {
                                hayPlacasEnColaDeEspera.clear()
                            }
                            hayPlacasEnColaDeEspera.add(placaSanitizada)
                            _colaPlacasState.value = hayPlacasEnColaDeEspera.toList()
                        }
                        verificaColaDeEspera()
                    } else {
                        if (placaSanitizada !in hayPlacasEnColaDeEspera && placaSanitizada != currentState.placaInput) {
                            if (hayPlacasEnColaDeEspera.size >= 5) {
                                hayPlacasEnColaDeEspera.clear()
                            }
                            hayPlacasEnColaDeEspera.add(placaSanitizada)
                            _colaPlacasState.value = hayPlacasEnColaDeEspera.toList()
                        }
                    }
                }
            }
        }
    }
    fun verificaColaDeEspera() {
        val currentState = _uiState.value
        if (currentState.currentStep == CaptureStep.CAPTURA_PLACA && hayPlacasEnColaDeEspera.isNotEmpty()) {
            if (currentState.placaInput.isBlank() && currentState.calleInput.isBlank() && currentState.numeroInput.isBlank()) {
                val sigPlaca = hayPlacasEnColaDeEspera.removeAt(0)
                _colaPlacasState.value = hayPlacasEnColaDeEspera.toList()
                _uiState.update { it.copy(placaInput = sigPlaca) }
                guardarPlacaYSolicitarAutorizacion(sigPlaca)
            }
        }
    }
    fun procesarSiguientePlacaEnCola() {
        if (hayPlacasEnColaDeEspera.isNotEmpty()) {
            val sigPlaca = hayPlacasEnColaDeEspera.removeAt(0)
            _colaPlacasState.value = hayPlacasEnColaDeEspera.toList()
            _uiState.update { it.copy(placaInput = sigPlaca) }
            guardarPlacaYSolicitarAutorizacion(sigPlaca)
        }
    }

    private fun cargarConfiguracionesIniciales() {

        //listadoMotivosPredefinidos = listOf("Visitante", "Uber/Taxi", "Residente sin tag", "Paqueteria", "Gas", "ComidaADomicilio", "Policia", "Camion Basura", "Grua", "Ambulancia")
        listadoMotivosPredefinidos = dataRaw.getTiposAccesos().filter { it.esVehicular }
        todosLosDomiciliosCache = dataRaw.getDomiciliosFullDict() as MutableMap<String, List<String>> //dataRaw.getDomiciliosUbicacion()
        registroVehicularlLast7Days = dataRaw.getRegistroVehicularlLast7Days()
        doorController = DoorController(getApplication())
        val urlGuardadaEnCache = mySettings.getString("URL_CAMARA_PLACAS_PREFERIDA", "")
        if (urlGuardadaEnCache.isNotEmpty()) {
            urlCamaraPlacasRtsp = urlGuardadaEnCache
            Log.d("ConfigCamara", "Cargando cámara de placas preferida desde caché: $urlCamaraPlacasRtsp")
        } else {
            //Obtener de la configuracion del archivo
            var camaraPlacaJson: JsonObject
            if (esModoSalida)
                camaraPlacaJson = mySettings.getJson("URL_CAMARA_PLACAS_SALIDA")
            else
                camaraPlacaJson = mySettings.getJson("URL_CAMARA_PLACAS_INGRESO")
            val rstp_user= mySettings.getString("RSTP_USER", "admin")
            val rstp_pass= mySettings.getString("RSTP_PASS", "admin123")
            val ipAProbar = "${camaraPlacaJson["ip"]?.jsonPrimitive?.content}:${camaraPlacaJson["port"]?.jsonPrimitive?.content}"
            val sufijo = camaraPlacaJson["stream"]?.jsonPrimitive?.content
            // Valor de respaldo por defecto de tu script original si el caché está limpio
            val urlCompletaRtsp = Uri.Builder()
                .scheme("rtsp")
                .encodedAuthority("${Uri.encode(rstp_user)}:${Uri.encode(rstp_pass)}@$ipAProbar")
                .appendPath(sufijo)
                .build()
            urlCamaraPlacasRtsp = urlCompletaRtsp.toString() //"rtsp://${rstp_user}:${rstp_pass}}@${camaraPlacaJson["ip"]?.jsonPrimitive?.content}:${camaraPlacaJson["port"]?.jsonPrimitive?.content}/${camaraPlacaJson["stream"]?.jsonPrimitive?.content}"
            mySettings.saveString("URL_CAMARA_PLACAS_PREFERIDA", urlCamaraPlacasRtsp)
        }
    }

    fun reiniciarAsistenteCompleto(porRegistroExitoso: Boolean = false) {
        Log.w("Vehicular", ">>>>> Reiniciar Asistente Completo ")
        timerJob?.cancel()
        whatsappPollingJob?.cancel()

        flujoResuelto.set(false)
        flujoSocketCasetaDisparado.set(false)
        flujoWhatsAppDisparado.set(false)
        flujoIVRDisparado.set(false)

        //Close whatsappAlert
        _whatsappStatus.value = WhatsappAuthStatus.Idle

        if(esModoSalida){
            _uiState.update {
                IngresoVehicularUiState(
                    currentStep = CaptureStep.SELECCION_CALLE,
                    lblTopMensaje = "A que domicilio ingreso?.",
                    subtitulosAsistente = "Indiqueme el domicilio al que ingreso, porfavor.",
                    segundosRestantes = TIMEOUT_RESET_ESTANDAR,
                    mencionarBienvenida = false, // Solo mencionar si viene de un éxito
                )
            }
        }else {
            _uiState.update {
                IngresoVehicularUiState(
                    currentStep = CaptureStep.SELECCION_MOTIVO,
                    lblTopMensaje = "Asistente iniciado. Seleccione motivo.",
                    subtitulosAsistente = "Indiqueme el motivo de su ingreso, porfavor.",
                    segundosRestantes = TIMEOUT_RESET_ESTANDAR,
                    mencionarBienvenida = porRegistroExitoso, // Solo mencionar si viene de un éxito
                    //mostrarSplash = false // Al reiniciar manualmente, quitamos el splash
                )
            }
        }
        subtitulosJob?.cancel()
        subtitulosJob = viewModelScope.launch {
            geminiVoiceAssistant.subtitulosState.collect { speechText ->
                _uiState.update { it.copy(subtitulosAsistente = speechText) }
            }
        }
        //Register this ViewModel's pipeline processor to the Application scope
        val app = getApplication<RondyApplication>()
        app.registroCallbackActivo = { calle, numero, nombre, motivo, placa ->
            procesarEntidadesExtraidasPorGemini(calle, numero, nombre, motivo, placa)
        }
        controlarCicloDeVidaDeStreaming()
        // Solo menciona la frase si el flag está activo (post-registro)
        if (_uiState.value.mencionarBienvenida) {
            geminiVoiceAssistant.forzarLocucionPorAltavoz("Bienvenido al condominio. Cual es el motivo de su ingreso?.")
            // Una vez dicha, bajamos el flag para que reinicios por inactividad no la repitan
            _uiState.update { it.copy(mencionarBienvenida = false) }
        }

        //Recargar los accesos de hoy
        registroVehicularlLast7Days = dataRaw.getRegistroVehicularlLast7Days()
        Log.w("Vehicular", ">>>>> FINALIZADO Reiniciar Asistente Completo ")

        iniciarTimerInactividad()
    }

    fun iniciarTimerInactividad() {
        Log.w("Vehicular", " iniciarTimerInactividad ")
        timerJob?.cancel()
        _uiState.update { it.copy(segundosRestantes = TIMEOUT_INACTIVIDAD_TOTAL) }
        timerJob = viewModelScope.launch(Dispatchers.Default) {
            try {
                while (isActive && _uiState.value.segundosRestantes > 0) {
                    delay(1000)

                    // Si el splash ya se está mostrando, no seguimos descontando
                    if (_uiState.value.mostrarSplash) break

                    val paso = _uiState.value.currentStep
                    if (paso == CaptureStep.PROCESANDO_AUTORIZACION || flujoResuelto.get()) {
                        continue
                    }
                    _uiState.update { current ->
                        current.copy(segundosRestantes = current.segundosRestantes - 1)
                    }
                }
                if (_uiState.value.segundosRestantes == 0) {
                    withContext(Dispatchers.Main) {
                        _uiState.update { it.copy(mostrarSplash = true) }
                        //reiniciarAsistenteCompleto()
                    }
                }
            } catch (e: CancellationException) {
                // Cancelación controlada
            }
        }
    }
    fun despertarAsistente(esPorVoz: Boolean = false) {
        Log.w("Vehicular", " despertarAsistente HOLA ")
        if (_uiState.value.mostrarSplash) {
            _uiState.update { it.copy(mostrarSplash = false) }

            if (esModoSalida)
                geminiVoiceAssistant.forzarLocucionPorAltavoz("HOLA!, Muestreme el QR o indiqueme el domicilio al que ingreso.")
            else
                // Al despertar por toque o voz "Hola", sí damos la bienvenida
                geminiVoiceAssistant.forzarLocucionPorAltavoz("Bienvenido al condominio. Indique el motivo de su visita.")
            iniciarTimerInactividad()
            reiniciarAsistenteCompleto()
        }
    }

    // -- CAMARAS
    fun actualizarUrlPlacasRtsp(nuevaUrl: String) {
        urlCamaraPlacasRtsp = nuevaUrl
        mySettings.saveString("URL_CAMARA_PLACAS_PREFERIDA", nuevaUrl)
        _camaraPlacaFalla.value = false
        controlarCicloDeVidaDeStreaming()
    }
    fun cambiarOrigenQrAHardwareIp(url: String) {
        usarCamaraLocalParaQr = false
        urlCamaraQrRtspFallback = url
        _camaraQrFalla.value = false
    }
    private fun controlarCicloDeVidaDeStreaming() {
        val paso = _uiState.value.currentStep
        val placaVacia = _uiState.value.placaInput.trim().isEmpty()

        if (paso == CaptureStep.SELECCION_MOTIVO || (paso == CaptureStep.CAPTURA_PLACA && placaVacia)) {
        //if (placaVacia){
            _vlcStreamActive.value = true
            Log.d("VLCManager", "Encendiendo Stream RTSP para lectura OCR de placas.")
        } else {
            _vlcStreamActive.value = false
            Log.d("VLCManager", "Apagando Stream RTSP para liberar memoria y ancho de banda.")
        }
        //evaluarPreferenciaPlacaExistente(_uiState.value.placaInput)
    }
    fun reportarFallaConexionPlacas() {
        _camaraPlacaFalla.value = true
        _vlcStreamActive.value = false
    }
    fun reportarFallaConexionQr() {
        _camaraQrFalla.value = true
    }
    fun convertFechafromQRtoInstant(fecha:String): Instant? {
        try {
            // Reemplaza la 'T' para homologar parseos ISO nativos de Java 8+
            val limpiaFecha = fecha.replace(" ", "T")
            // Si no contiene indicador de zona horaria Z, se concatena para asegurar compatibilidad UTC
            val formatoIso = if (!limpiaFecha.endsWith("Z")) limpiaFecha + "Z" else limpiaFecha

            val fechaCreacionInstant = java.time.Instant.parse(formatoIso)
            return fechaCreacionInstant
        } catch (e: Exception) {
            Log.e("ValidacionQR", "Error al procesar la estampa de tiempo UTC del QR: ${e.message}")
        }
        return null
    }
    fun procesarContenidoQrDetectado(rawText: String) {
        if (qrCooldownActivo || flujoResuelto.get()) return

        // 1. FILTRO: Validación estricta del prefijo de seguridad "ginn"
        if (!rawText.startsWith("ginn")) {
            qrCooldownActivo = true
            // 🔴 POP-UP ROJO: QR Inválido (No pertenece a la aplicación)
            val msg="Código QR Inválido. No pertenece al sistema del condominio."
            geminiVoiceAssistant.forzarLocucionPorAltavoz(msg)
            _whatsappStatus.value = WhatsappAuthStatus.Error(msg)

            viewModelScope.launch(Dispatchers.Main) {
                delay(5000) // Sostiene el pop-up por 5 segundos exactos
                reiniciarAsistenteCompleto()
                qrCooldownActivo = false
            }
            return
        }
        // 2. DESENPAQUETADO: Limpieza del payload
        val payloadLimpio = rawText.substring(4).trim()
        qrCooldownActivo = true
        val msg="Leyendo código QR... Verificando credenciales"
        //geminiVoiceAssistant.forzarLocucionPorAltavoz(msg)
        _whatsappStatus.value = WhatsappAuthStatus.Info(msg)
        _uiState.update { current ->
            current.copy(
                qrData = payloadLimpio,
                lblTopMensaje = "Leyendo código QR... Verificando credenciales.",
                currentStep = CaptureStep.PROCESANDO_AUTORIZACION
            )
        }

        viewModelScope.launch(Dispatchers.Default) {
            // 3. CONSULTA: Buscar el QR en la capa de persistencia local indexada
            var registroQrList: List<Any> = dataRaw.getQR(payloadLimpio)
            if (registroQrList.isEmpty()) {
                registroQrList = dataRaw.getQR(payloadLimpio, forceLoad = true)
            }

            // 4. FILTRO: Verificar existencia en base de datos (Requiere mínimo 8 columnas indexadas)
            if (registroQrList.isEmpty() || registroQrList.size < 7) {
                withContext(Dispatchers.Main) {
                    // 🟡 POP-UP AMARILLO: QR Inexistente (Se usa Info para representar el Warning visual)
                    val msg="QR inexistente en el sistema."
                    geminiVoiceAssistant.forzarLocucionPorAltavoz(msg)
                    _whatsappStatus.value = WhatsappAuthStatus.Error(msg)
                    delay(4000)
                    reiniciarAsistenteCompleto()
                    qrCooldownActivo = false
                }
                return@launch
            }

            // Mapeo posicional estricto del registro según tu layout:
            // [0: md5, 1: calle, 2: numero, 3: nombre, 4: placas, 5: telefono_creador, 6: fecha_creado, 7: vencido]
            val calleQr           = registroQrList[1].toString()
            val numeroQr          = registroQrList[2].toString()
            val nombreInvitadoQr  = registroQrList[3].toString()
            val placasQr          = registroQrList[4].toString()
            val telefonoCreadorQr = registroQrList[5].toString()
            val fechaCreadoStr    = registroQrList[6].toString() // Ejemplo: "2026-06-02T01:02:33.236622"
            val fechaCreado       = convertFechafromQRtoInstant(fechaCreadoStr) // Ejemplo: "2026-06-02T01:02:33.236622"
            val estaVencidoFlag   = registroQrList[7].toString()
            val mas72Horas = fechaCreado?.plus(72, java.time.temporal.ChronoUnit.HOURS)?.isBefore(java.time.Instant.now())
                ?: false

            // 5. FILTRO: Verificar si ya fue marcado previamente como quemado/vencido ("1")
            if (estaVencidoFlag == "1" && !esModoSalida ) {
                withContext(Dispatchers.Main) {
                    // 🟡 POP-UP AMARILLO: QR Vencido por uso previo
                    val msg="QR vencido, este ya ha sido utilizado anteriormente."
                    geminiVoiceAssistant.forzarLocucionPorAltavoz(msg)
                    _whatsappStatus.value = WhatsappAuthStatus.Alerta(msg)
                    delay(5000)
                    reiniciarAsistenteCompleto()
                    qrCooldownActivo = false
                }
                return@launch
            }

            if (mas72Horas) {
                // Quemamos el token de inmediato en la base de datos local
                dataRaw.vencerQR(payloadLimpio)
                withContext(Dispatchers.Main) {
                    // 🟡 POP-UP AMARILLO: Expiración de ventana de tiempo
                    val msg="QR de más de 72 hrs ya no es válido."
                    geminiVoiceAssistant.forzarLocucionPorAltavoz(msg)
                    _whatsappStatus.value = WhatsappAuthStatus.Alerta(msg)
                    delay(5000)
                    reiniciarAsistenteCompleto()
                    qrCooldownActivo = false
                }
                return@launch
            }

            // 7. EVALUACIÓN: Regla del Caso Especial de Amenidades ("TERRAZA" / Áreas Comunes)
            val esCasoTerraza = calleQr.uppercase().contains("TERRAZA")

            if (esCasoTerraza) {
                var esMismoDia = true
                try {
                    // Extrae solo la porción de fecha "YYYY-MM-DD"
                    val diaCreado = fechaCreadoStr.split("T")[0]
                    val diaActual = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault()).format(java.util.Date())

                    if (diaCreado != diaActual) {
                        esMismoDia = false
                    }
                } catch (e: Exception) {
                    esMismoDia = false
                }

                if (!esMismoDia) {
                    // Si es otro día, procedemos a vencerlo formalmente
                    dataRaw.vencerQR(payloadLimpio)
                    withContext(Dispatchers.Main) {
                        val msg="QR de Terraza caducado. Solo era válido para el día de su creación."
                        geminiVoiceAssistant.forzarLocucionPorAltavoz(msg)
                        _whatsappStatus.value = WhatsappAuthStatus.Alerta(msg)
                        delay(7000)
                        reiniciarAsistenteCompleto()
                        qrCooldownActivo = false
                    }
                    return@launch
                }
            }

            // 8. CIERRE DE ACCESO Y QUEMA DE TOKEN (Si pasa todos los filtros de seguridad)
            if (!flujoResuelto.compareAndSet(false, true)) return@launch
            timerJob?.cancel()

            // Si NO es caso terraza (o es el mismo día de terraza pero requiere protección de un solo uso), se quema el QR
            if (!esCasoTerraza) {
                dataRaw.vencerQR(payloadLimpio)
            }
            // Re-inyectamos los datos estructurados del QR directo al UI State para la transacción
            _uiState.update { current ->
                current.copy(
                    calleInput = calleQr,
                    numeroInput = numeroQr,
                    conductorInput = nombreInvitadoQr,
                    placaInput = if (placasQr.isNotEmpty()) placasQr else "SIN PLACA REG",
                    tipoInput = if (esCasoTerraza) "Invitado Terraza" else "Invitado QR",
                    qrData = payloadLimpio,
                    descripcionInput = "Acceso validado exitosamente vía Código QR [$calleQr:$numeroQr]",
                    status = "AUTORIZADO QR RONDY"
                )
            }

            // 9. PERSISTENCIA: Ejecución del guardado transaccional final unificado
            withContext(Dispatchers.Main) {
                // 🟢 POP-UP VERDE: Acceso Autorizado con Destino Explicitado
                _whatsappStatus.value = WhatsappAuthStatus.Autorizado
                if (esModoSalida) {
                    _uiState.update { it.copy(lblTopMensaje = "AUTORIZADO - HASTA LUEGO") }
                    geminiVoiceAssistant.forzarLocucionPorAltavoz("Hasta luego.")
                }else {
                    _uiState.update { it.copy(lblTopMensaje = "ACCESO AUTORIZADO - BIENVENIDO") }
                    geminiVoiceAssistant.forzarLocucionPorAltavoz("Código QR aceptado.")
                }
                delay(3000)

                // Disparamos la lógica de almacenamiento e imágenes
                ejecutarGuardadoTransaccionalFinal(_uiState.value)

                // 10. NOTIFICACIÓN COMPLEMENTARIA: Caso especial Terraza avisa al creador por WhatsApp
                if (!esModoSalida && esCasoTerraza && telefonoCreadorQr.isNotEmpty()) {
                    val telefonoDestinoNotif = listOf(telefonoCreadorQr.telefonoParaTwilio())

                    // Creamos un registro bitácora temporal solo para alimentar el payload del mánager de mensajería
                    val accesoDummy = AccesoBitacora(
                        fechaCreado = fechaCreadoStr, fechaIngreso = fechaCreadoStr,
                        placa = _uiState.value.placaInput, calle = calleQr, numero = numeroQr,
                        tipo = "Invitado Terraza (Multi-uso Diario)", conductor = nombreInvitadoQr,
                        descripcion = "Tu invitado ha ingresado usando el QR de la Terraza.",
                        foto1Url = urlFoto1, foto2Url = urlFoto2, qrData = payloadLimpio, fechaSalida = "", status = "AUTORIZADO"
                    )

                    // Hilo secundario IO dedicado para despachar la alerta sin congelar la UI de salida de la pantalla
                    viewModelScope.launch(Dispatchers.IO) {
                        try {
                            WhatsAppNotificationManager.despacharNotificacionesDomicilio(
                                telefonos = telefonoDestinoNotif,
                                acceso = accesoDummy,
                                mySettings = mySettings
                            )
                        } catch (e: Exception) {
                            Log.e("NotifTerraza", "Fallo al enviar confirmación de uso QR al copropietario: ${e.message}")
                        }
                    }
                }

                // Mantiene el banner verde de éxito en la pantalla física del guardia por 4 segundos antes de liberar la fila
                delay(4000)
                reiniciarAsistenteCompleto()
                qrCooldownActivo = false
            }

        }
    }

    // --- ACCIONES SECUENCIALES DEL FLUJO DE CAPTURA ---

    fun seleccionarMotivo(sel_motivo: String) {
        iniciarTimerInactividad()

        //Buscar motivo en listado
        val motivo = listadoMotivosPredefinidos.find{ it.name.uppercase() == sel_motivo.uppercase() || it.name.contains(sel_motivo,ignoreCase = true) || sel_motivo.contains(it.name,ignoreCase = true) }
        if (motivo != null ) {

            if(motivo.EsEmergencia) {
                // Caso Especial: Excepción Inmediata sin Dirección
                if (!flujoResuelto.compareAndSet(false, true)) return

                // Detenemos inmediatamente los timers y la escucha activa
                timerJob?.cancel()
                orquestadorJob?.cancel()

                val numerosdom =
                    if (motivo.numeroDefault.isNotEmpty()) motivo.numeroDefault.split(",") else listOf(
                        "1"
                    )
                val calledom =
                    if (motivo.calleDefault.isNotEmpty()) motivo.calleDefault else "Administracion"

                numerosdom.forEach { numero ->
                    _uiState.update {
                        it.copy(
                            tipoInput = motivo.name,
                            motivoInput = motivo,
                            calleInput = calledom,
                            numeroInput = numero,
                            conductorInput = "SERVICIO PÚBLICO / EMERGENCIA",
                            descripcionInput = "Ingreso Exprés: $motivo",
                            status = "AUTORIZADO"
                        )
                    }
                    // Guardamos directo sin pedir confirmaciones
                    ejecutarGuardadoTransaccionalFinal(_uiState.value)
                }
                viewModelScope.launch(Dispatchers.Main) {
                    // 🟢 POP-UP VERDE: Acceso Autorizado con Destino Explicitado
                    _whatsappStatus.value = WhatsappAuthStatus.Autorizado
                    if(!esModoSalida) {
                        geminiVoiceAssistant.forzarLocucionPorAltavoz("ACCESO AUTORIZADO - BIENVENIDO")
                        _uiState.update { it.copy(lblTopMensaje = "ACCESO AUTORIZADO - BIENVENIDO") }
                    }else {
                        geminiVoiceAssistant.forzarLocucionPorAltavoz("Hasta luego.")
                        _uiState.update { it.copy(lblTopMensaje = "AUTORIZADO - HASTA LUEGO") }
                    }
                    delay(5000)
                    reiniciarAsistenteCompleto()
                }
            }
            else{
                //MOTIVO VALIDO
                _uiState.update { it.copy(
                    tipoInput = motivo.name,
                    motivoInput = motivo,
                ) }
                //hay domicilio default en el motivo? y esta vacio
                if (motivo.calleDefault.isNotEmpty() && motivo.numeroDefault.isNotEmpty() && (_uiState.value.calleInput.isEmpty() || _uiState.value.numeroInput.isEmpty())) {
                    _uiState.update {
                        it.copy(
                            calleInput = motivo.calleDefault,
                            numeroInput = motivo.numeroDefault,
                        )
                    }
                }
                evaluaDatosMaquinaDeEstados()
            }
        } else {
            //NO HAY MOTIVO VALIDO
            _uiState.update { it.copy(
                    subtitulosAsistente = "🤖 No reconozco el motivo '$sel_motivo'. Elija uno de la lista.",
                    currentStep = CaptureStep.SELECCION_MOTIVO,
                    tipoInput = ""
                ) }
            return
        }
    }

    fun seleccionarCalle(calle: String) {
        iniciarTimerInactividad()
        _uiState.update {
            it.copy(
                calleInput = calle,
                numeroInput = "",
                lblTopMensaje = "Seleccione el número de casa para la calle $calle:"
            )
        }
        evaluaDatosMaquinaDeEstados()
    }

    fun seleccionarNumero(numero: String) {
        iniciarTimerInactividad()
        // 1. Validar si el motivo actual seleccionado es Paquetería
        if (!esModoSalida && _uiState.value.motivoInput?.variosDomicilios ?: false ) {
            // 🚀 DESVÍO: En lugar de pasar a pedir el nombre, mandamos esta dirección a la lista interna
            // Pasamos la calle que ya estaba guardada en el estado y el número que acaba de llegar
            registrarDireccionPaqueteriaActualYPreguntar(_uiState.value.calleInput, numero)
        } else {
            _uiState.update {
                it.copy(
                    numeroInput = numero,
                    //currentStep = CaptureStep.CAPTURA_NOMBRE,
                    lblTopMensaje = "Ingrese el nombre del conductor:"
                )
            }
            evaluaDatosMaquinaDeEstados()
        }
        //controlarCicloDeVidaDeStreaming()
    }

    fun confirmarDireccion(respuesta: String){
        iniciarTimerInactividad()
        if (respuesta.contains("SI")){
            if (!esModoSalida && _uiState.value.motivoInput?.variosDomicilios ?: false ) {
                // Si el reingreso inteligente detecta paquetería, registramos esa primera casa y preguntamos por más
                registrarDireccionPaqueteriaActualYPreguntar(_uiState.value.calleInput, _uiState.value.numeroInput)
            } else {
                _uiState.update {
                    it.copy(
                        //currentStep = CaptureStep.CAPTURA_NOMBRE,
                        lblTopMensaje = "Ingrese el nombre del conductor:"
                    )
                }
                evaluaDatosMaquinaDeEstados()
            }
        }else{
            _uiState.update {
                it.copy(
                    calleInput = "",
                    numeroInput = "",
                    //currentStep = CaptureStep.SELECCION_CALLE,
                    lblTopMensaje = "Indique la calle de destino:"
                )
            }
            evaluaDatosMaquinaDeEstados()
        }
        //controlarCicloDeVidaDeStreaming()
    }

    fun guardarNombreYPasarAPlacas(nombre: String) {
        iniciarTimerInactividad()
        _uiState.update {
            it.copy(
                conductorInput = nombre.uppercase(),
                //currentStep = CaptureStep.CAPTURA_PLACA,
                lblTopMensaje = "Valide la placa tecleada o leída por la cámara:"
            )
        }
        evaluaDatosMaquinaDeEstados()
        //controlarCicloDeVidaDeStreaming()
    }

    fun registrarDireccionPaqueteriaActualYPreguntar(calle: String, numero: String) {
        val listaActual = _uiState.value.direccionesPaqueteria.toMutableList()
        listaActual.add(Pair(calle, numero))

        _uiState.update {
            it.copy(
                direccionesPaqueteria = listaActual,
                currentStep = CaptureStep.PREGUNTA_OTRA_DIRECCION,
                lblTopMensaje = "Dirección registrada (${calle} #${numero}). ¿Viene a otra dirección?"
            )
        }
        geminiVoiceAssistant.forzarLocucionPorAltavoz("¿Viene a otra dirección?")
    }

    fun responderPreguntaOtraDireccion(quiereOtra: Boolean) {
        if (quiereOtra) {
            // Regresa el flujo a la captura de dirección limpando las variables de apoyo temporal
            _uiState.update {
                it.copy(
                    calleInput = "",
                    numeroInput = "",
                    currentStep = CaptureStep.SELECCION_CALLE,
                    lblTopMensaje = "Indique la siguiente calle de destino:"
                )
            }
            geminiVoiceAssistant.forzarLocucionPorAltavoz("Indíqueme la siguiente calle.")
        } else {
            // Terminó el recorrido. Pasamos directamente a capturar los datos del chofer
            _uiState.update {
                it.copy(
                    currentStep = CaptureStep.CAPTURA_NOMBRE,
                    lblTopMensaje = "Ingrese el nombre del conductor:"
                )
            }
            geminiVoiceAssistant.forzarLocucionPorAltavoz("Indíqueme el nombre del conductor.")
        }
    }

    fun registrarPlaca(placaOcr: String) {
        val limpia = placaOcr.extraerPlaca() ?: ""
        if (limpia.length >= 3) {
            if (limpia != _uiState.value.placaInput) {
                _uiState.update { it.copy(placaInput = limpia.toString()) }

                //Hay que procesar esta placa, si es reingreso y fue exitoso y no se ha capturado datos, usar los anteriores para completar
                //y solicitar autorizacion
                //Si es salida, debe validar que las placas tengan un registro de ingreso activo, cerrarlo y despedir a la visita.
                if ((!esModoSalida && _uiState.value.currentStep == CaptureStep.SELECCION_MOTIVO) ||
                    (esModoSalida && _uiState.value.currentStep == CaptureStep.SELECCION_CALLE) ){
                    viewModelScope.launch(Dispatchers.Default) {
                        val ultimoAccesoBitacora = dataRaw.getBitacoraUltimoAcceso(limpia)
                        if (ultimoAccesoBitacora.isEmpty() || ultimoAccesoBitacora.size < 10) {
                            //No hay registros en la base de datos
                            return@launch
                        }
                        Log.d("ValidacionPlaca","Se encontro un registro de bitacora para la placa: $limpia - $ultimoAccesoBitacora")
                        // Mapeo posicional estricto del registro según tu layout:
                        val calle          = ultimoAccesoBitacora[3].toString()
                        val numero        = ultimoAccesoBitacora[4].toString()
                        val tipo           = ultimoAccesoBitacora[5].toString()
                        val nombreInvitado = ultimoAccesoBitacora[6].toString()
                        val status         = ultimoAccesoBitacora[12].toString()

                        //Es denegado nos salimos y que haga registro nuevo
                        if (status.esDenegado() == true) return@launch

                        val motivoAcesso = listadoMotivosPredefinidos.find { it.name.uppercase() == tipo.uppercase() }
                        if (! esModoSalida ) {
                            //TIpo Motivo no es de tipo valido para Recuperar datos historicos

                            if (motivoAcesso == null                        //No hay motivo validao
                                || motivoAcesso.EsEmergencia                //es tipo de emeregencia
                                || motivoAcesso.esVehicular == false        //no es acceso vehiucular
                                || motivoAcesso.RequierePermisoAdmon        //Requiere permiso de administrador
                                || motivoAcesso.autorizadoPorCaseta         //Caseta autoriza
                                || motivoAcesso.variosDomicilios            //Puede tener varios domicilios
                            ) return@launch

                            // CIERRE DE ACCESO (Si pasa todos los filtros de seguridad)
                            if (!flujoResuelto.compareAndSet(false,true)) return@launch
                            timerJob?.cancel()

                            _uiState.update {
                                it.copy(
                                    calleInput = calle,
                                    numeroInput = numero,
                                    tipoInput = motivoAcesso.name,
                                    motivoInput = motivoAcesso,
                                    conductorInput = nombreInvitado,
                                    subtitulosAsistente = "Bienvenido de nuevo ${nombreInvitado}.",
                                    currentStep = CaptureStep.CONFRMAR_DOMICILIO
                                )
                            }
                            evaluaDatosMaquinaDeEstados()

                        }else{
                            //Modo salida
                            if (!flujoResuelto.compareAndSet(false,true)) return@launch
                            timerJob?.cancel()

                            _uiState.update {
                                it.copy(
                                    calleInput = calle,
                                    numeroInput = numero,
                                    tipoInput = motivoAcesso?.name ?: "",
                                    motivoInput = motivoAcesso,
                                    conductorInput = nombreInvitado,
                                )
                            }
                            ejecutarFiltrosDeSeguridadCompleto(conAutorizacion = false)
                        } //End modo salida
                    }
                }

                // Apagar la cámara de inmediato para liberar recursos (Principio de UI Optimista)
                controlarCicloDeVidaDeStreaming()
            }
        }
    }

    fun guardarPlacaYSolicitarAutorizacion(placa: String){
        ///La placa es VALIDA? si es formato de placa?
        var placaSanitizada=placa.extraerPlaca()
        if ( placaSanitizada == null || placaSanitizada.isEmpty()){
            if (!esModoSalida){
                _uiState.update { it.copy(
                    subtitulosAsistente = "🤖 La placa '$placa', No es valida! porfavor ingrese su placa en formato correcto.",
                    placaInput = ""
                ) }
                evaluaDatosMaquinaDeEstados()
                return
            }
            else{
                placaSanitizada=placa
            }
        }

        _uiState.update { it.copy(placaInput = placaSanitizada) }

        if (!esModoSalida && _uiState.value.motivoInput!= null && _uiState.value.motivoInput!!.variosDomicilios && _uiState.value.direccionesPaqueteria.size > 1) {
            // CASO ESPECIAL: Es un recorrido. No se pide autorización, se procesan ráfagas de inserción
            if (!flujoResuelto.compareAndSet(false, true)) return
            timerJob?.cancel()

            viewModelScope.launch(Dispatchers.Default) {
                val chofer = _uiState.value.conductorInput
                val matricula = _uiState.value.placaInput
                val tipoReg = _uiState.value.tipoInput
                val direccionesAProcesar = _uiState.value.direccionesPaqueteria.toList()

                // Limpiamos la lista del estado de inmediato para que quede huérfana de ejecuciones extras
                _uiState.update { it.copy(direccionesPaqueteria = emptyList()) }

                direccionesAProcesar.forEach { (calle, numero) ->
                    val estadoIndividual = _uiState.value.copy(
                        calleInput = calle,
                        numeroInput = numero,
                        conductorInput = chofer,
                        placaInput = matricula,
                        tipoInput = tipoReg,
                        status = "AUTORIZADO",
                        descripcionInput = "Recorrido Multidireccional. Autorización Automática."
                    )
                    // Ejecuta inserciones transaccionales independientes respetando tu mutex por cada casa
                    geminiVoiceAssistant.forzarLocucionPorAltavoz("Autorizado Bienvenido.")
                    ejecutarGuardadoTransaccionalFinal(estadoIndividual)
                    delay(500) // Pequeño espacio para desahogo de procesos e imágenes
                }

                withContext(Dispatchers.Main) {
                    geminiVoiceAssistant.forzarLocucionPorAltavoz("ACCESO AUTORIZADO - BIENVENIDO")
                    delay(5000)
                    reiniciarAsistenteCompleto()
                }
            }
        }
        else{
            //####### SALIDA ########
            Log.w("Vehicular", "GuardarPlacasySolicitarAutorizacion SALIDA currentSteap: CaptureStep.PROCESANDO_AUTORIZACION.")
            _uiState.update {
                it.copy(
                    lblTopMensaje = "SOLICITANDO AUTORIZACION... espere un poco",
                    currentStep = CaptureStep.PROCESANDO_AUTORIZACION
                )
            }
            viewModelScope.launch {
                geminiVoiceAssistant.forzarLocucionPorAltavoz("Estamos solicitando Autorizacion al Residente, espere un poco.")
            }
            controlarCicloDeVidaDeStreaming()
            ejecutarFiltrosDeSeguridadCompleto()
        }
    }

    fun evaluaDatosMaquinaDeEstados(){
        val estadoActual = _uiState.value

        // Si ya está procesando una autorización, congelamos cambios de pasos
        if (estadoActual.currentStep == CaptureStep.PROCESANDO_AUTORIZACION) return

        when {
            estadoActual.tipoInput.isEmpty() && !esModoSalida -> {
                geminiVoiceAssistant.forzarLocucionPorAltavoz("Indiqueme el motivo de su ingreso, porfavor.")
                _uiState.update { it.copy(currentStep = CaptureStep.SELECCION_MOTIVO) }
            }

            // Si es paquetería y no ha capturado ninguna dirección en la lista, pide la primera
            !esModoSalida && estadoActual.motivoInput?.variosDomicilios == true  && estadoActual.direccionesPaqueteria.isEmpty() && estadoActual.calleInput.isEmpty() -> {
                geminiVoiceAssistant.forzarLocucionPorAltavoz("Indiqueme la calle del domicilio.")
                _uiState.update { it.copy(currentStep = CaptureStep.SELECCION_CALLE) }
            }

            // Si es paquetería y está respondiendo la pregunta del bucle
            estadoActual.currentStep == CaptureStep.PREGUNTA_OTRA_DIRECCION -> {
                // Mantiene el estado visual congelado hasta que responda SI o NO por voz/botón
            }

            // Para cualquier otro motivo que no tenga dirección capturada
            (esModoSalida || estadoActual.motivoInput?.variosDomicilios != true) && estadoActual.calleInput.isEmpty() -> {
                geminiVoiceAssistant.forzarLocucionPorAltavoz("Indiqueme la calle del domicilio.")
                _uiState.update { it.copy(currentStep = CaptureStep.SELECCION_CALLE) }
            }

            (esModoSalida || estadoActual.motivoInput?.variosDomicilios != true) && estadoActual.numeroInput.isEmpty() -> {
                geminiVoiceAssistant.forzarLocucionPorAltavoz("Indiqueme el numero del domicilio.")
                _uiState.update { it.copy(currentStep = CaptureStep.SELECCION_NUMERO) }
            }

            (!esModoSalida && estadoActual.conductorInput.isEmpty()) ||
                    ( esModoSalida && estadoActual.conductorInput == "OTRO") -> {
                geminiVoiceAssistant.forzarLocucionPorAltavoz("Indiqueme el nombre del conductor.")
                _uiState.update { it.copy(currentStep = CaptureStep.CAPTURA_NOMBRE) }
            }

            esModoSalida && estadoActual.conductorInput.isEmpty() -> {
                geminiVoiceAssistant.forzarLocucionPorAltavoz("Seleccione o digame su nombre.")
                _uiState.update { it.copy(currentStep = CaptureStep.SELECCIONA_INGRESO_PREVIO) }
            }

            estadoActual.placaInput.isEmpty() -> {
                geminiVoiceAssistant.forzarLocucionPorAltavoz("Indiqueme su placa.")
                _uiState.update { it.copy(currentStep = CaptureStep.CAPTURA_PLACA) }
            }

            else -> {
                // ¡DATOS COMPLETOS VIA ASISTENTE DE VOZ! Ejecuta la solicitud final
                guardarPlacaYSolicitarAutorizacion(estadoActual.placaInput)
            }
        }
        controlarCicloDeVidaDeStreaming()
    }

//    // --- VALIDACIONES REGISTROS INTELIGENCIA
//    fun evaluarPreferenciaPlacaExistente(_placa: String) {
//        val placaDetectada = _placa.extraerPlaca().toString()
//        if (placaDetectada.isEmpty() == true)
//            return
//        viewModelScope.launch(Dispatchers.Default) {
//
//            val ultimoRegistro = dataRaw.getBitacoraUltimoAcceso(placaDetectada)
//
//            if (ultimoRegistro.isNotEmpty()) {
//                val tipo      = ultimoRegistro[5].toString()
//                val conductor = ultimoRegistro[6].toString()
//                val matchTipo = listadoMotivosPredefinidos.find { it.name.uppercase() == tipo.uppercase() }
//
//                //Si puede ser excepcion dinamica seguro un servicio que puede venir a mas de un domicilio
//                if (matchTipo != null && matchTipo.excepcionesDinamicas) {
//                    val calle = if (_uiState.value.calleInput.isNotEmpty()) _uiState.value.calleInput else ""
//                    val numero = if (_uiState.value.numeroInput.isNotEmpty()) _uiState.value.numeroInput else ""
//                    _uiState.update {
//                        it.copy(
//                            placaInput = placaDetectada,
//                            conductorInput = conductor,
//                            tipoInput = matchTipo.name,
//                            motivoInput = matchTipo,
//                            calleInput = calle, // Reset addressing for app-based services
//                            numeroInput = numero,
//                            subtitulosAsistente = "Bienvenido de nuevo ${conductor}.",
//                            currentStep = CaptureStep.SELECCION_CALLE
//                        )
//                    }
//                    geminiVoiceAssistant.forzarLocucionPorAltavoz("Bienvenido de nuevo ${conductor}. ¿A qué domicilio se dirige hoy?")
//                }
//                else {
//                    // Visits or Residents without electronic TAGs y que no tenga ya capturado estos datos
//                    val calle = if (_uiState.value.calleInput.isNotEmpty()) _uiState.value.calleInput else ultimoRegistro[3].toString()
//                    val numero = if (_uiState.value.numeroInput.isNotEmpty()) _uiState.value.numeroInput else ultimoRegistro[4].toString()
//                    _uiState.update {
//                        it.copy(
//                            placaInput = placaDetectada,
//                            conductorInput = conductor,
//                            tipoInput = tipo,
//                            motivoInput = matchTipo,
//                            calleInput = calle,
//                            numeroInput = numero,
//                            subtitulosAsistente = "Bienvenido de nuevo ${conductor}.",
//                            currentStep = CaptureStep.CONFRMAR_DOMICILIO
//                        )
//                    }
//                    geminiVoiceAssistant.forzarLocucionPorAltavoz("Bienvenido de nuevo ${conductor}. ¿Va al domicilio ${calle} número ${numero}?")
//                }
//            }
//        }
//    }
//
    fun ejecutarFiltrosDeSeguridadCompleto(conAutorizacion: Boolean = true) {
        val calle = _uiState.value.calleInput
        val numero= _uiState.value.numeroInput
        viewModelScope.launch(Dispatchers.Default) {
            val currentState = _uiState.value

            // 1. Core Check: Delinquent Address Evaluation (Domicilios Morosos)
            Log.w("Vehicular", "ejecutarFiltrosDeSeguridadCompleto .... validar Moroso ${calle}:${numero}")
            val esMoroso = dataRaw.esDomicilioMoroso(calle, numero)
            if (esMoroso) {
                Log.w("Vehicular", "ejecutarFiltrosDeSeguridadCompleto .... ES MOROSO")
                val motivoDenegacion = "RESTRICCION POR MOROSIDAD DEL DOMICILIO $calle $numero"
                _uiState.update {
                    it.copy(
                        mostrarPanelResultadoDerecho = true,
                        resultadoEsAutorizado = false,
                        status = "DENEGADO",
                        descripcionInput = motivoDenegacion
                    )
                }
                withContext(Dispatchers.Main) {
                    ejecutarGuardadoTransaccionalFinal(_uiState.value)
                    _whatsappStatus.value = WhatsappAuthStatus.Denegado
                    geminiVoiceAssistant.forzarLocucionPorAltavoz(
                        "Lo sentimos, pero este domicilio tiene restringido el servicio por morosidad. " +
                                "Comuníquese con el residente para que el mismo vaya a abrir la pluma o reciba sus pedidos en la caseta. " +
                                "Por favor, muévase de la fila para permitir que otros autos ingresen y estaciónese donde no estorbe el flujo vehicular."
                    )
                    delay(10000)
                    reiniciarAsistenteCompleto()
                }

                return@launch
            }

            // 2. Matrix Validation: Dynamic Exception Check Engine
            Log.w("Vehicular", "ejecutarFiltrosDeSeguridadCompleto .... buscar excepciones")
            val excepcionActiva = buscarExcepcionParaDomicilio(calle, numero, currentState.conductorInput, currentState.placaInput)
            if (!esModoSalida && excepcionActiva != null) {
                Log.w("Vehicular", "ejecutarFiltrosDeSeguridadCompleto .... EXCEPCION ACTIVA")
                // Hay excepcion de un solo USO y es del mismo tipo el ingreso
                val matchTipo = listadoMotivosPredefinidos.find { it.name.uppercase().contains(excepcionActiva.conductor.uppercase())  }
                if (matchTipo!=null && matchTipo.excepcionesDinamicas) {
                    dataRaw.vencerExcepcion(excepcionActiva.id) // Immediate single-use consumption burn

                    withContext(Dispatchers.Main) {
                        _whatsappStatus.value = WhatsappAuthStatus.Autorizado
                        _uiState.update { it.copy(lblTopMensaje = "ACCESO AUTORIZADO - BIENVENIDO") }

                        geminiVoiceAssistant.forzarLocucionPorAltavoz("Autorizado Bienvenido.")
                        ejecutarGuardadoTransaccionalFinal(_uiState.value)
                        delay(5000)
                        reiniciarAsistenteCompleto()
                    }
                    return@launch
                }else{
                    //Hay excepcion entonces ejecutar lo que dice la excepcion
                    withContext(Dispatchers.Main) {
                        _uiState.update {
                            it.copy(
                                mostrarPanelResultadoDerecho = true,
                                resultadoEsAutorizado = excepcionActiva.resultadoEsAutorizado,
                                status = excepcionActiva.status,
                                descripcionInput = "APLICACION DE EXCEPCION CODIGO: ${excepcionActiva.id} - ${excepcionActiva.descripcion}",
                            )
                        }
                        ejecutarGuardadoTransaccionalFinal(_uiState.value)
                        delay(5000)
                        reiniciarAsistenteCompleto()
                    }
                    return@launch
                }


            }

            // 3. Permisos
            if(!esModoSalida && _uiState.value.motivoInput?.RequierePermisoAdmon == true){
                Log.w("Vehicular", "ejecutarFiltrosDeSeguridadCompleto .... buscar permisos validos")
                val permisosHoy = dataRaw.getPermisosCache_DeHoy()
                val permisoDom = permisosHoy.find {
                    it[1].toString().equalsIgnoreCase(calle) && it[2].toString().equalsIgnoreCase(numero)
                }
                //El permiso esta Denegado o no existe?
                if (permisoDom == null || "1 Si si X".contains(permisoDom[11].toString(), ignoreCase = true) == false) {
                    Log.w("Vehicular", "ejecutarFiltrosDeSeguridadCompleto .... no hay PERMISO y es REQUERIDO")
                    val motivoDenegacion = "No hay PERMISO activo para $calle $numero"
                    _uiState.update {
                        it.copy(
                            mostrarPanelResultadoDerecho = true,
                            resultadoEsAutorizado = false,
                            status = "DENEGADO",
                            descripcionInput = motivoDenegacion
                        )
                    }
                    withContext(Dispatchers.Main) {
                        ejecutarGuardadoTransaccionalFinal(_uiState.value)
                        _whatsappStatus.value = WhatsappAuthStatus.Denegado
                        geminiVoiceAssistant.forzarLocucionPorAltavoz(
                            "Lo siento el residente no tiene permiso activo para el ingreso de Trabajos o Mudanzas. " +
                                    "Comuníquese con el residente para que el mismo vaya a abrir la pluma. " +
                                    "Por favor, muévase de la fila para permitir que otros autos ingresen y estaciónese donde no estorbe el flujo vehicular."
                        )
                        delay(10000)
                        reiniciarAsistenteCompleto()
                    }
                    return@launch
                }
            }

            // 4. Fallback: Base authorization flow sequence if no flags are triggered
            if (!esModoSalida && conAutorizacion) {
                Log.w("Vehicular", "ejecutarFiltrosDeSeguridadCompleto .... Solicitar Autorizacion por IVR y Whatsapp")
                iniciarFlujoAutorizacionWhatsapp()
            }
            else {
                ejecutarGuardadoTransaccionalFinal(_uiState.value)
            }

        }
    }
    private fun buscarExcepcionParaDomicilio(calle: String, numero: String, conductor: String, placa: String): ExcepcionRondin? {
        val listadoExcepciones = dataRaw.getExcepcionesDomicilio(calle, numero)
        val fechaActual = java.util.Date()

        for (exc in listadoExcepciones) {
            val status      = exc[10].toString()
            val fechaInicio = exc[7].toString()
            val fechaFin    = exc[8].toString()
            val conductor_ex= exc[3].toString()
            val placas_ex   = exc[4].toString()
            val descripcion = exc[5].toString()
            val status_vs_descripcion= exc[6].toString()
            if (!status.equals("aprobada", ignoreCase = true)) continue

            // Parse limits
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
            val inicio = try { sdf.parse(fechaInicio) } catch(e: Exception) { null }
            val fin = try { sdf.parse(fechaFin) } catch(e: Exception) { null }

            if (inicio != null && fin != null) {
                if (fechaActual.before(inicio) || fechaActual.after(fin)) continue // Out of lifetime frame boundary
            }

            // Verification layers
            val tieneConductorFiltrado = conductor_ex.isNotEmpty()
            val tienePlacaFiltrada = placas_ex.isNotEmpty()

            val posiblesDenegados: List<String> = listOf("NO","MOROSO","NIEGA ACCESO","DENEGADO")
            val esDenegado = posiblesDenegados.any { palabra ->
                status_vs_descripcion.contains(palabra, ignoreCase = true)
            }
            val excepcion = ExcepcionRondin(
                id = exc[0].toString(),
                calle = calle,
                numero = numero,
                placas = placa,
                conductor= conductor_ex,
                resultadoEsAutorizado = !esDenegado,
                status = status_vs_descripcion,
                descripcion = descripcion
            )

            if (!tieneConductorFiltrado && !tienePlacaFiltrada) {
                return excepcion // Universal Address Global Exception rule match
            }

            val coincideConductor = tieneConductorFiltrado && conductor_ex.equals(conductor, ignoreCase = true)
            val coincidePlaca = tienePlacaFiltrada && placas_ex.equals(placa, ignoreCase = true)

            if (coincideConductor || coincidePlaca) {
                return excepcion // Match found
            }
        }
        return null
    }


    // --- PROCESAMIENTO CON WHATSAPP Y ENLACE DE RENDERING API ---
    private fun informarOtrosCopropietarios(token: String, telQuienes: List<List<Any>>, quienValido: String, respuesta: String, basePayload: ValidarVisitaRequest) {
        viewModelScope.launch(Dispatchers.IO) {
            for (row in telQuienes) {
                val telefono = row[2].toString()
                try {
                    val infoPayload = basePayload.copy(
                        telefono = telefono,
                        quien_valido = quienValido,
                        respuesta = respuesta
                    )
                    apiService.informarRespuestaVisita(token, infoPayload)
                } catch (e: Exception) {
                    Log.e("WhatsappPolling", "Fallo al despachar notificación de cierre a: $telefono", e)
                }
            }
        }
    }

    ////////////////////////////////////////////////////
    ///////////////////// GUARDADO /////////////////////
    private fun ejecutarGuardadoTransaccionalFinal(state: IngresoVehicularUiState) {
        viewModelScope.launch {
            // Validación de reentrada atómica para evitar duplicados por dobles clics táctiles
            if (guardarMutex.isLocked) return@launch

            Log.w("Vehicular", "ejecutarGuardadoTransaccionalFinal .... INICIAR GUARDADO")
            guardarMutex.withLock {
                _uiState.update { it.copy(lblTopMensaje = "Procesando registro...") }

                // 1. Generar estampas de tiempo unificadas para consistencia de datos
                val fechaActualStr = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault()).format(java.util.Date())
                val horaActualStr = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
                val timestampCombinado = "$fechaActualStr $horaActualStr"
                val esDenegado = state.status.esDenegado()
                val esAutorizado = !esDenegado

                //ES INGRESO GUARDAR FOTOS
                if (!esModoSalida || state.motivoInput != null) {
                    val app = getApplication<RondyApplication>()
                    val bitmapPlacaLive: Bitmap? = app.imagenesCallBackActivo?.invoke("PLACA")
                    val bitmapRostroLive: Bitmap? = app.imagenesCallBackActivo?.invoke("ROSTRO")
                    _uiState.update { it.copy(lblTopMensaje = "Almacenando evidencias...") }

                    Log.w("Vehicular", "ejecutarGuardadoTransaccionalFinal .... guardar imagenes en la nube")
                    val uploadAndCloseJob = async(context = Dispatchers.IO) {
                        // Feature 4: Temporal 30-day Image Ephemeral Upload Module
                        val urlPlaca = CloudStorageManager.subirImagenTemporal(
                            context = getApplication(),
                            fileName = "placa_${state.placaInput}_${System.currentTimeMillis()}.jpg",
                            bitmap = bitmapPlacaLive,
                            calidad = 60,
                            mySettings = mySettings
                        )
                        val urlRostro = CloudStorageManager.subirImagenTemporal(
                            context = getApplication(),
                            fileName = "rostro_${state.placaInput}_${System.currentTimeMillis()}.jpg",
                            bitmap = bitmapRostroLive,
                            calidad = 60,
                            mySettings = mySettings
                        )

                        Pair(urlPlaca, urlRostro)
                    }

                    val (url1, url2) = uploadAndCloseJob.await()
                    urlFoto1 = url1
                    urlFoto2 = url2

                    // Feature 5: Update previous open records lacking 'fechaSalida'
                    Log.w("Vehicular", "ejecutarGuardadoTransaccionalFinal .... cerrar cualquier SALIDA pendiente de ${state.placaInput}")
                    dataRaw.actulizarSalidaAccesos(state.placaInput, timestampCombinado, "salida CORREGIDA POR APP RONDY")

                    //  Construir la Entidad Estructurada para DataRawRondin (Alineada a las 13 columnas de Sheets)
                    val accesoBitacora = AccesoBitacora(
                        fechaCreado = timestampCombinado,
                        fechaIngreso = timestampCombinado,
                        placa = state.placaInput,
                        calle = state.calleInput,
                        numero = state.numeroInput,
                        tipo = state.tipoInput,
                        conductor = state.conductorInput,
                        descripcion = state.descripcionInput,
                        foto1Url = urlFoto1,
                        foto2Url = urlFoto2,
                        qrData = state.qrData,
                        fechaSalida = "",
                        status = if (esAutorizado) "AUTORIZADO RONDY" else "DENEGADO RONDY"
                    )

                    _uiState.update { it.copy(
                        lblTopMensaje = if (esAutorizado) "ACCESO AUTORIZADO" else "ACCESO DENEGADO",
                        mostrarPanelResultadoDerecho = true,
                        resultadoEsAutorizado = esAutorizado,
                        resultadoMotivoPrincipal = if (esAutorizado) "¡PASE ENTRADA!" else "INGRESO PROHIBIDO",
                        resultadoMotivoDetalle = state.descripcionInput
                    ) }

                    // Envío Distribuido al Nodo Central (Caseta Padre) protegido contra fallas de red
                    try {
                        // Se ejecuta de manera asíncrona dedicada para no colgar el flujo si el servidor TCP tarda en responder
                        withContext(Dispatchers.IO) {
                            //socketClient.enviarRegistroACaseta(msg)
                            networkManager.replicarIngreso(accesoBitacora)
                        }
                    } catch (e: Exception) {
                        Log.e("IngresoVehicularVM", "Fallo de red local en Ktor Socket (Caseta remota inaccesible). Continuando en modo Offline-First.", e)
                    }

                    // 5. Persistir de forma inmediata en la capa de datos unificada de la app (RAM + MySettings + Queue)
                    _uiState.update { it.copy(lblTopMensaje = "Guardando en bitácora local...") }
                    val guardadoLocalExitoso = withContext(Dispatchers.IO) {
                        Log.w("Vehicular", "ejecutarGuardadoTransaccionalFinal .... salvando bitacora ${accesoBitacora}")
                        dataRaw.addBitacoraAccesos(accesoBitacora)
                    }

                    if (!guardadoLocalExitoso) {
                        Log.e("Vehicular", "Error crítico al intentar indexar el acceso en las estructuras de DataRawRondin.")
                    }

                    // Feature 6: WhatsApp Async Double Notification Pipeline (Template + Images)
                    Log.w("Vehicular", "ejecutarGuardadoTransaccionalFinal .... enviando notificacion Whatsapp")
                    val telefonosDomicilio = dataRaw.getWhatsappTelefonosDomicilio(state.calleInput, state.numeroInput)
                    val telefonosFiltrados: List<String> = telefonosDomicilio.map { fila ->
                        fila[2].toString()
                    }
                    WhatsAppNotificationManager.despacharNotificacionesDomicilio(
                        telefonos = telefonosFiltrados,
                        acceso = accesoBitacora,
                        mySettings = mySettings
                    )
                }
                else {
                    //######## ES SALIDA ############
                    // Feature 5: Update previous open records lacking 'fechaSalida'
                    Log.w("Vehicular", "ejecutarGuardadoTransaccionalFinal SALIDA.... updateBitacora Salidas pendientes placa: ${state.placaInput}")
                    var regEntrada = dataRaw.getBitacoraUltimoAcceso(state.placaInput, descartarSalidas = true)
                    while (!regEntrada.isEmpty()) {
                        dataRaw.actulizarSalidaAccesos(
                            state.placaInput,
                            timestampCombinado,
                            "SALIDA REGISTRADA RONDY",
                            fecha_creado = regEntrada[1].toString())
                        regEntrada = dataRaw.getBitacoraUltimoAcceso(state.placaInput, descartarSalidas = true)
                    }

                    Log.w("Vehicular", "ejecutarGuardadoTransaccionalFinal SALIDA.... Mostrar panel de autorizacion")
                    _uiState.update { it.copy(
                        lblTopMensaje = if (esAutorizado) "HASTA LUEGO" else "ACCESO DENEGADO",
                        mostrarPanelResultadoDerecho = true,
                        resultadoEsAutorizado = esAutorizado,
                        resultadoMotivoPrincipal = if (esAutorizado) "¡ADIOS!" else "SALIDA DENEGADA",
                        resultadoMotivoDetalle = state.descripcionInput
                    ) }
                }

                //####### ABRIR PLUMA ####
                if (esAutorizado) {
                    Log.w("Vehicular", "ejecutarGuardadoTransaccionalFinal SALIDA.... Abrir PLUMA")
                    viewModelScope.launch {
                        doorController.abrirPuertaConfigurada()
                        if (!esModoSalida)
                            geminiVoiceAssistant.forzarLocucionPorAltavoz("Bienvenido pase ${state.conductorInput}.")
                        else
                            geminiVoiceAssistant.forzarLocucionPorAltavoz("Hasta luego ${state.conductorInput}.")
                    }
                }


                // Retraso controlado para permitir que el operario visualice el estatus en la pantalla antes del reset
                viewModelScope.launch {
                    Log.w("Vehicular", "ejecutarGuardadoTransaccionalFinal SALIDA.... Delay de 4 segundos")
                    delay(4000)

                    // Complete Reset & wipe visual panels
                    Log.w("Vehicular", "ejecutarGuardadoTransaccionalFinal SALIDA.... Ocultar panel autorizacion")
                    _uiState.update {
                        it.copy(
                            mostrarPanelResultadoDerecho = false,
                            lblTopMensaje = ""
                        )
                    }
                    // Retorna el flujo guiado al paso 1, apaga el Timer de Inactividad y reestablece parámetros de IA
                    reiniciarAsistenteCompleto()
                }

            }
        }
    }
    ////////////////////////////////////////////////////
    ////////////////////////////////////////////////////

    //----NUEVO FLUJO DE AUTORIZACION----------------
    //Arquitectura Visual del Flujo de Eventos
    // Inicio: Se lee la base de datos offline.
    //     Si NO hay teléfonos: Salta la espera -> Lanza IVR de inmediato.
    //     Si SÍ hay teléfonos:
    //          Inicia contador visual en pantalla (1s en 1s).
    //          Hilo 1: Inicia Polling de WhatsApp (Consulta cada 3s).
    //          Hilo 2: Espera pasiva de 30s -> Lanza llamada IVR.
    //          Hilo 3: Espera pasiva de 60s -> Envía Socket a Caseta.
    // Fin del Flujo (Cualquiera de estas 4 opciones destruye a las demás):
    //      WhatsApp responde -> Notifica a copropietarios -> Guarda con Mutex -> Muestra resultado 4s -> Reset.
    //      IVR responde -> Guarda con Mutex -> Muestra resultado 4s -> Reset.
    //      Error de Red (WhatsApp/IVR) -> Despacha Socket Caseta de inmediato -> Cancela flujo.
    //      Timeout Total (5 min) -> Muestra pantalla grande de error -> Guarda como "visita_acceso_no_respondido".

    // ==========================================
    // 2. ORQUESTADOR CENTRAL DEL FLUJO MULTI-CANAL (UCM & TWILIO & CASETA SOCKET)
    // ==========================================
    fun iniciarFlujoAutorizacionWhatsapp() {
        val state = _uiState.value.copy()

        // Cancelar de forma segura cualquier hilo o residuo visual anterior
        orquestadorJob?.cancel()
        whatsappPollingJob?.cancel()
        timerJob?.cancel()

        // Reiniciar los estados atómicos
        flujoResuelto.set(false)
        flujoIVRDisparado.set(false)
        flujoWhatsAppDisparado.set(false)
        flujoSocketCasetaDisparado.set(false)

        // Si el motivo de acceso requiere autorización por Caseta exclusivamente
        if (state.motivoInput?.autorizadoPorCaseta == true) {
            orquestadorJob = viewModelScope.launch(Dispatchers.IO) {
                withTimeout(120.seconds) {
                    dispararSocketCasetaManual(state)
                }
            }
            return
        }

        // 1. Obtener y normalizar teléfonos de la dirección
        val telWhatsappDireccion = dataRaw.getWhatsappTelefonosDomicilio(state.calleInput, state.numeroInput)
        val listaNormalizada = mutableListOf<String>()
        for (row in telWhatsappDireccion) {
            if (row.size <= 2) continue
            val tel = row[2].toString().trim()
            val nuevoTel = when {
                tel.length == 12 && tel.startsWith("52") -> "9" + tel.substring(2)
                tel.length == 10 -> "9" + tel
                else -> continue
            }
            listaNormalizada.add(nuevoTel)
        }

        val cantidad = listaNormalizada.size
        val telefonosArray = when {
            cantidad == 0 -> emptyList()
            cantidad == 1 -> listOf(listaNormalizada[0], listaNormalizada[0], listaNormalizada[0])
            cantidad == 2 -> listOf(listaNormalizada[0], listaNormalizada[1], listaNormalizada[0])
            else -> listaNormalizada.take(3)
        }

        // Si no hay teléfonos registrados, despachar Socket a Caseta directamente como respaldo
        if (telefonosArray.isEmpty()) {
            orquestadorJob = viewModelScope.launch(Dispatchers.IO) {
                withTimeout(120.seconds) {
                    dispararSocketCasetaManual(state)
                }
            }
            return
        }

        // Temporizador cronómetro de hasta 120 segundos configurables
        val startTime = System.currentTimeMillis()
        val maxTimeoutSecs = 120L
        timerJob = viewModelScope.launch(Dispatchers.Main) {
            while (isActive && !flujoResuelto.get()) {
                val elapsedSeconds = ((System.currentTimeMillis() - startTime) / 1000).toInt()
                if (elapsedSeconds > maxTimeoutSecs) break
                var msg = "Solicitando autorizacion...    ${elapsedSeconds}seg"
                if (flujoSocketCasetaDisparado.get()) msg += "\n Preguntando Autorizacion Guardia Caseta..."
                _whatsappStatus.update { WhatsappAuthStatus.Info(msg) }
                _uiState.update { it.copy(
                    currentStep = CaptureStep.PROCESANDO_AUTORIZACION,
                    tiempoTranscurrido = elapsedSeconds
                ) }
                delay(1000.milliseconds)
            }
        }

        // Orquestador asíncrono en IO con límite de 120 segundos
        orquestadorJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                withTimeout((maxTimeoutSecs * 1000L).milliseconds) {
                    // SUB-HILO DE RESPALDO: Espera pasiva de 60 segundos para activar el Socket de Caseta si el residente no responde
                    launch {
                        delay(90.seconds)
                        dispararSocketCasetaManual(state)
                    }

                    val tokenApi = "Bearer " + mySettings.getString("TOKEN_API_BOTCASETA", "")
                    val ivrControlType = mySettings.getString("IVR_CONTROL_TYPE", "UCM")

                    // Configuración UCM
                    val ucmIp = mySettings.getString("UCM_IP", "")
                    val ucmPort = mySettings.getString("UCM_PUERTO_AMI", "5038").toIntOrNull() ?: 5038
                    val ucmUser = mySettings.getString("UCM_USR_AMI", "")
                    val ucmPass = mySettings.getString("UCM_PSS_AMI", "")
                    val ucmExt = mySettings.getString("UCM_IVR_EXT", "1000")
                    val ucmManager = UCMCallManager(ucmIp, ucmPort, ucmUser, ucmPass, ucmExt)

                    val tmpMensajesWhatsapp = mutableListOf<String>()
                    val mensajesWaAcumulados = mutableListOf<String>()

                    // Ciclo de intentos de llamadas (Intento 1, 2, 3)
                    for ((idx, telefono) in telefonosArray.withIndex()) {
                        if (flujoResuelto.get() || !isActive) break

                        val numOculto = if (telefono.length >= 2) "xxxxxxxxxx${telefono.takeLast(2)}" else telefono

                        withContext(Dispatchers.Main) {
                            _uiState.update { it.copy(lblTopMensaje = "Intento ${idx + 1}: Llamando número .... $numOculto..") }
                        }
                        Log.i("IVR", "Ejecutando intento ${idx + 1} hacia teléfono normalizado: $telefono (Controlador: $ivrControlType)")

                        var razonFallaIvr = "Sin respuesta / Timeout"
                        var llamadaResuelta = false

                        if (ivrControlType.equals("UCM", ignoreCase = true)) {
                            val respUcm = ucmManager.enviarSolicitudAcceso(
                                numeroDestino = telefono,
                                nombre = state.conductorInput,
                                tipo = state.tipoInput,
                                timeoutEsperaSegundos = 30
                            )
                            if (!flujoResuelto.get()) {
                                if (respUcm.status == "EXITOSO") {
                                    llamadaResuelta = true
                                    if (respUcm.resultado == "ACEPTADO") {
                                        terminarFlujoConGanador {
                                            _whatsappStatus.value = WhatsappAuthStatus.Autorizado
                                            procesarEjecucionGuardadoFinal(state, telefono, "visita_acceso_permitido")
                                        }
                                        return@withTimeout
                                    } else if (respUcm.resultado == "DENEGADO") {
                                        terminarFlujoConGanador {
                                            _whatsappStatus.value = WhatsappAuthStatus.Denegado
                                            procesarEjecucionGuardadoFinal(state, telefono, "visita_acceso_denegado")
                                        }
                                        return@withTimeout
                                    }
                                } else if (respUcm.status in listOf("NO_CONTESTADA", "RECHAZADA_OCUPADO", "COLGO_SIN_ACCION", "ocupado", "colgo", "error", "TIMEOUT", "FALLO_LINEA_TRONCAL")) {
                                    razonFallaIvr = respUcm.status
                                } else {
                                    razonFallaIvr = respUcm.status
                                }
                            }
                        } else {
                            try {
                                callIVR_Twilio(state, telefono)
                            } catch (e: Exception) {
                                razonFallaIvr = "Twilio Error: ${e.message}"
                            }
                        }

                        if (llamadaResuelta || flujoResuelto.get()) break

                        // Si el IVR falla, enviar mensaje de WhatsApp y abrir hilo de polling para este teléfono
                        if (telefono !in tmpMensajesWhatsapp) {
                            mensajesWaAcumulados.add("intentado mensaje whatsapp....a $numOculto (${razonFallaIvr.lowercase()})")
                            withContext(Dispatchers.Main) {
                                _whatsappStatus.value = WhatsappAuthStatus.Info(mensajesWaAcumulados.joinToString("\n"))
                            }
                            tmpMensajesWhatsapp.add(telefono)

                            launch {
                                ejecutarPollingWhatsappParaTelefono(state, telefono, telefonosArray, tokenApi)
                            }
                        }

                        if (!flujoResuelto.get()) {
                            withContext(Dispatchers.Main) {
                                _uiState.update { it.copy(lblTopMensaje = "Esperando respuesta remota por WhatsApp...") }
                            }
                        }
                    }

                    while (isActive && !flujoResuelto.get()) {
                        delay(500.milliseconds)
                    }
                }
            } catch (e: TimeoutCancellationException) {
                if (flujoResuelto.compareAndSet(false, true)) {
                    Log.w("IngresoVehicular", "!!! SIN RESPUESTA // NO CONTESTÓ en 120s. DENEGANDO ACCESO AUTOMÁTICO")
                    withContext(Dispatchers.Main) {
                        _whatsappStatus.value = WhatsappAuthStatus.Timeout
                    }
                    procesarEjecucionGuardadoFinal(state, "TIMEOUT", "visita_acceso_denegado")
                }
            }
        }
    }

    private suspend fun ejecutarPollingWhatsappParaTelefono(
        state: IngresoVehicularUiState,
        telIvrNormalizado: String,
        todosLosTelsIvr: List<String>,
        tokenApiHeader: String
    ) {
        val telLimpio = if (telIvrNormalizado.startsWith("9")) telIvrNormalizado.substring(1) else telIvrNormalizado
        val telWhatsappFormato = if (telLimpio.length == 10) "52$telLimpio" else telLimpio

        Log.i("WA Thread", "Monitoreando activamente WhatsApp para el destino: $telWhatsappFormato")
        val baseDataWa = ValidarVisitaRequest(
            telefono = telWhatsappFormato,
            calle = state.calleInput,
            numero = state.numeroInput,
            placas = state.placaInput,
            nombre = state.conductorInput,
            tiporegistro = state.tipoInput
        )

        while (currentCoroutineContext().isActive && !flujoResuelto.get()) {
            try {
                val response = apiService.validarVisita(tokenApiHeader, baseDataWa)
                if (response.isSuccessful) {
                    val js = response.body()
                    if (js != null) {
                        val lastAct = js.last_actividad
                        val fechaLastActividad = js.fecha_ultima_actualizacion ?: ""

                        if (validarVigenciaUtc(fechaLastActividad)) {
                            if (flujoResuelto.get()) break

                            if (lastAct == "visita_acceso_permitido" || lastAct == "visita_acceso_denegado") {
                                terminarFlujoConGanador {
                                    val telsLimpiosResto = mutableListOf<String>()
                                    for (t in todosLosTelsIvr) {
                                        val tL = if (t.startsWith("9")) t.substring(1) else t
                                        val tW = if (tL.length == 10) "52$tL" else tL
                                        if (tW != telWhatsappFormato) {
                                            telsLimpiosResto.add(tW)
                                        }
                                    }
                                    val msgResolutivo = if (lastAct == "visita_acceso_permitido") "Acceso permitido" else "Acceso denegado"
                                    // Informar a otros copropietarios
                                    viewModelScope.launch(Dispatchers.IO) {
                                        for (ot in telsLimpiosResto) {
                                            try {
                                                val payloadInf = baseDataWa.copy(
                                                    telefono = ot,
                                                    quien_valido = telWhatsappFormato,
                                                    respuesta = msgResolutivo
                                                )
                                                apiService.informarRespuestaVisita(tokenApiHeader, payloadInf)
                                            } catch (e: Exception) {
                                                Log.e("WA Thread", "Error al informar limpieza a $ot: ${e.message}")
                                            }
                                        }
                                    }

                                    _whatsappStatus.value = if (lastAct == "visita_acceso_permitido") WhatsappAuthStatus.Autorizado else WhatsappAuthStatus.Denegado
                                    procesarEjecucionGuardadoFinal(state, telWhatsappFormato, lastAct)
                                }
                                return
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("WA Thread", "Excepción en hilo de WhatsApp para $telWhatsappFormato: ${e.message}")
            }
            delay(3000)
        }
    }

    private suspend fun dispararSocketCasetaManual(state: IngresoVehicularUiState) {
        // Valida que el mensaje de contingencia a la pantalla física del guardia se envíe solo una vez
        if (flujoSocketCasetaDisparado.compareAndSet(false, true)) {
            Log.w(
                "RondyNetwork",
                "Despachando evento socket hacia el dispositivo de la Caseta Física."
            )

            val accesoBitacora = AccesoBitacora(
                placa = state.placaInput,
                calle = state.calleInput,
                numero = state.numeroInput,
                tipo = state.tipoInput,
                conductor = state.conductorInput,
                descripcion = state.descripcionInput,
                qrData = state.qrData
            )
            networkManager.solicitarAutorizacionCaseta(accesoBitacora)

            // El bucle lee atómicamente el valor mientras sea true
            var segundosRestantes = 60
            while (currentCoroutineContext().isActive && !flujoResuelto.get() && segundosRestantes > 0){
                try {
                    if (segundosRestantes % 3 == 0) {
                        //Verificar Estatus respuesta
                        when (networkManager.RESPUESTA_SOLICITAR_AUTORIZACION.get()) {
                            "AUTORIZADO" -> {
                                flujoSocketCasetaDisparado.set(false)
                                terminarFlujoConGanador {
                                    _whatsappStatus.value = WhatsappAuthStatus.Autorizado
                                    procesarEjecucionGuardadoFinal(
                                        state,
                                        "CASETA",
                                        "visita_acceso_permitido"
                                    )
                                }
                                return
                            }

                            "DENEGADO" -> {
                                flujoSocketCasetaDisparado.set(false)
                                terminarFlujoConGanador {
                                    _whatsappStatus.value = WhatsappAuthStatus.Denegado
                                    procesarEjecucionGuardadoFinal(
                                        state,
                                        "CASETA",
                                        "visita_acceso_denegado"
                                    )
                                }
                                return
                            }
                        }
                    }
                }catch (e: Exception) {
                    flujoSocketCasetaDisparado.set(false)
                    manejarFalloCriticoEnCanal(state, "Fallo de conexión en red en Socket Flow: ${e.message}")
                    return
                }
                delay(1000)
                segundosRestantes--
            }
        }
    }
    private suspend fun callIVR_Twilio(state: IngresoVehicularUiState, telFijo: String){
        try {
//            val conmGPE = ConmutadorManager(context = getApplication())
//            Log.e("TwilioIVR", "conmutador ######## SENDING.....")
//            val res=conmGPE.gestionarAutorizacionAcceso("1079","192.168.5.77","Pedro Infante","Guadalupe 79","Visita","cdrapi","cdrapiMesa2020")
//            Log.e("TwilioIVR", "conmutador ######## res: ${res}")
//            return

            //invocar la petición HTTP que dispara tu telefonía IVR.
            val telTO = telFijo.telefonoParaTwilio()
            if (telTO.isEmpty()) return
            val TWILIO_ACCOUNT_SID = mySettings.getString("TWILIO_ACCOUNT_SID","TIWILIO ACCOUNT SID")
            val TWILIO_TOKEN    = mySettings.getString("TWILIO_TOKEN", "TWILIO_TOKEN")
            val TWILIO_URL_FLOW = mySettings.getString("TWILIO_URL_FLOW", "https://studio.twilio.com/v2/Flows/xxxxx/Executions")
            val TWILIO_TELEFONO = mySettings.getString("TWILIO_TELEFONO", "+12394454165")
            val client = OkHttpClient()
            val formBody = FormBody.Builder()
                .add("To", telTO) // Teléfono del condómino extraído de row[2]
                .add("From", TWILIO_TELEFONO) // Tu número comprado en Twilio
                .add("Parameters", "{\"calle\":\"${state.calleInput}\", \"numero\":\"${state.numeroInput}\", \"conductor\":\"${state.conductorInput}\",\"motivo\":\"${state.tipoInput}\"}")
                .build()
            val request = Request.Builder()
                .url(TWILIO_URL_FLOW)
                .addHeader("Authorization", Credentials.basic(TWILIO_ACCOUNT_SID, TWILIO_TOKEN))
                .post(formBody)
                .build()
            withContext(Dispatchers.IO) {
                try {
                    val response = client.newCall(request).execute()
                    if (!response.isSuccessful) {
                        Log.e("TwilioIVR", "Error al disparar flujo: ${response.code}")
                        flujoIVRDisparado.set(false)
                        manejarFalloCriticoEnCanal(state, "Fallo API Twilio Studio")
                    }
                } catch (e: Exception) {
                    flujoIVRDisparado.set(false)
                    manejarFalloCriticoEnCanal(state, "Excepción de red al llamar a Twilio: ${e.message}")
                }
            }

        } catch (e: Exception) {
            // ESPECIFICACIÓN: Si la API del IVR falla, activa de inmediato la Caseta física por Socket
            manejarFalloCriticoEnCanal(state, "Excepción en canal telefónico IVR: ${e.message}")
        }
    }
    private inline fun terminarFlujoConGanador(crossinline uiBlock: () -> Unit) {
        // Si compareAndSet encuentra 'false', lo pasa a 'true' de forma atómica y entra al bloque.
        // Si ya era 'true' (porque otro canal ganó la carrera), se salta por completo evitando duplicidad.
        if (flujoResuelto.compareAndSet(false, true)) {
            orquestadorJob?.cancel() // Detiene delays y peticiones HTTP de los otros canales en paralelo
            timerJob?.cancel()
            runBlocking(Dispatchers.Main) {
                uiBlock()
            }
        }
    }
    private fun manejarFalloCriticoEnCanal(state: IngresoVehicularUiState, razon: String) {
        Log.e("OrquestadorFlujo", razon)
        // ESPECIFICACIÓN: Disparo inmediato del socket si ocurre un error en cualquier flujo
//        if (flujoSocketCasetaDisparado.get() == false)
//            runBlocking(Dispatchers.Main) {
//                dispararSocketCasetaManual(state)
//            }
        //Si aun hay un flow corriendo, no se debe cancelar, solo avisar que uno fallo
        if (flujoIVRDisparado.get() || flujoWhatsAppDisparado.get() || flujoSocketCasetaDisparado.get()) {
            _uiState.update { it.copy(subtitulosAsistente = "Fallo en flujo: \"$razon\"") }
        }else {
            //Todos los flujos terminaron, cancelar el acceso
            if (flujoResuelto.compareAndSet(false, true)) {
                orquestadorJob?.cancel()
                timerJob?.cancel()
                runBlocking(Dispatchers.Main) {
                    val msg =
                        "Error critico al solicitar autorizacion, se deniega el acceso, razon:${razon}"
                    geminiVoiceAssistant.forzarLocucionPorAltavoz(msg)
                    _whatsappStatus.value = WhatsappAuthStatus.Error(msg)
                    delay(5000.milliseconds)
                    cancelarFlujoPorError()
                }
            }
        }
    }
    private fun manejarTerminacionPorTimeout(state: IngresoVehicularUiState) {
        if (flujoResuelto.compareAndSet(false, true)){
            timerJob?.cancel()
            orquestadorJob?.cancel()
            runBlocking(Dispatchers.Main) {
                val mensajeDenegacionLargo = "No se obtuvo ninguna respuesta, no fue posible contactar al residente, favor de comunicarse directamente con él, su acceso ha sido denegado por seguridad, por favor salga de la fila para permitir a otros visitantes ingresar."
                geminiVoiceAssistant.forzarLocucionPorAltavoz(mensajeDenegacionLargo)

                // ESPECIFICACIÓN: Guarda el registro como no autorizado automáticamente
                val stateTimeout = state.copy(
                    descripcionInput = "Acceso denegado por expiración de tiempo (Timeout general)",
                    status = "visita_acceso_no_respondido",
                    lblTopMensaje = "ACCESO DENEGADO POR TIMEOUT")

                // Actualizamos el status de WhatsApp para que la Activity se entere del mensaje largo
                _whatsappStatus.value = WhatsappAuthStatus.Error(mensajeDenegacionLargo)

                ejecutarGuardadoTransaccionalFinal(stateTimeout)

                delay(5000.milliseconds)
                reiniciarAsistenteCompleto()
            }
        }
    }
    private fun validarVigenciaUtc(fechaLastActividad: String): Boolean {
        if (fechaLastActividad.length <= 10) return false
        return try {
            val formatoIsoStandard = fechaLastActividad.replace(" ", "T") + "Z"
            val dateUtcLast = Instant.parse(formatoIsoStandard)
            val ahoraUtc = Instant.now()
            !dateUtcLast.plus(5, ChronoUnit.MINUTES).isBefore(ahoraUtc)
        } catch (e: DateTimeParseException) {false}
    }
    private fun procesarEjecucionGuardadoFinal(state: IngresoVehicularUiState, quienValido: String, estatusFinal: String) {
        viewModelScope.launch(Dispatchers.Main) {
            _whatsappStatus.value = WhatsappAuthStatus.Idle

            // Dar formato detallado a la columna de descripción de quién procesó la entrada
            val mensajeModificado = when (quienValido) {
                "IVR_LLAMADA" -> "Autorizado por llamada telefónica IVR"
                "TIMEOUT" -> "Acceso denegado por expiración de tiempo"
                "SINTELEFONO" -> "Domicilio sin TELEFONOS registrados"
                "CASETA" -> "Procesado por VIGILANTE CASETA"
                else -> "Whatsapp respondio:..(${quienValido.takeLast(3)})"
            }

            // Invocamos la función transaccional pasándole el estatus mapeado
            val stateModificado = state.copy(
                descripcionInput = mensajeModificado,
                status = estatusFinal
            )
            ejecutarGuardadoTransaccionalFinal(stateModificado)
        }
    }
    fun cancelarSolicitudManual() {
        orquestadorJob?.cancel()
        whatsappPollingJob?.cancel()
        timerJob?.cancel()
        _whatsappStatus.value = WhatsappAuthStatus.Idle
        geminiVoiceAssistant.forzarLocucionPorAltavoz("Proceso cancelado")
        reiniciarAsistenteCompleto()
    }
    private fun cancelarFlujoPorError() {
        orquestadorJob?.cancel()
        whatsappPollingJob?.cancel()
        timerJob?.cancel()
        _whatsappStatus.value = WhatsappAuthStatus.Idle
        reiniciarAsistenteCompleto()
    }
    //----FINALIZA FLUJO DE AUTORIZACION-----------------


    // --- PROCESADOR DE ENTRADAS DE VOZ DE GEMINI (Match forzado de Catálogo) ---
    fun procesarEntradaVozAsistenteGemini(textoEscuchado: String) {

        val query = textoEscuchado.trim().lowercase()
        if (query.isEmpty() || query.length < 2) return

        iniciarTimerInactividad()

        // Si está en splash y dice "Hola" o algo coherente
        if (_uiState.value.mostrarSplash) {
            if (query.contains("hola", ignoreCase = true) || query.length > 10) {
                despertarAsistente(esPorVoz = true)
                //return // No procesamos Gemini aún, solo despertamos
            }
        }

        // Actualizamos el estado para que el guardia vea en pantalla lo que el usuario dictó
        _uiState.update { it.copy(subtitulosAsistente = "🎤 Escuchado: \"$textoEscuchado\"") }
        val pasoActual = _uiState.value.currentStep

        val listaPalabras = query.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val numeroDePalabras = listaPalabras.size

        // ESTRATEGIA EN LÍNEA: Si hay red, delegamos la extracción estructurada a Gemini
        viewModelScope.launch(Dispatchers.Default) {
            if (numeroDePalabras == 1) {
                Log.d("ViewModelIA", "Comando de una sola palabra detectado ('$query'). Evitando Gemini.")
                procesarEntradaVozLocalFallback(query.uppercase(), pasoActual)
                return@launch
            }
            if (dataRaw.isNetworkAvailable()) {
                viewModelScope.launch(Dispatchers.IO) {
                    try {
                        // Estructuramos el estado actual en un JSON para dárselo como contexto a Gemini
                        val datosAcumuladosJson = """
                    {
                      "esModoSalida": "${esModoSalida}",
                      "paso_actual": "${pasoActual.name}",
                      "motivo_actual": "${_uiState.value.tipoInput}",
                      "calle_actual": "${_uiState.value.calleInput}",
                      "numero_actual": "${_uiState.value.numeroInput}",
                      "nombre_actual": "${_uiState.value.conductorInput}",
                      "placa_actual": "${_uiState.value.placaInput}"
                    }
                """.trimIndent()

                        // Llamamos a la infraestructura que creamos en la Fase 1 (GeminiVoiceAssistant)
                        // El SDK procesará la locución libre del usuario y rellenará los campos correspondientes
                        timerJob?.cancel()
                        geminiVoiceAssistant.procesarEntradaVoz(textoEscuchado, datosAcumuladosJson)
                        //iniciarTimerInactividad()

                    } catch (e: Exception) {
                        Log.e("ViewModelIA", "Error en el pipeline de Gemini: ${e.message}")
                        // Si la llamada a la nube truena, caemos de forma segura en el emparejador local
                        withContext(Dispatchers.Main) {
                            procesarEntradaVozLocalFallback(query, pasoActual)
                        }
                    }
                }
            } else {
                // ESTRATEGIA FUERA DE LÍNEA: Procesamiento determinista mediante comandos directos
                procesarEntradaVozLocalFallback(query, pasoActual)
            }
        }
    }
    /** Validar output IA */
    private fun procesarEntidadesExtraidasPorGemini(calle: String, numero: String, nombre: String, tipo: String, placa: String) {
        viewModelScope.launch(Dispatchers.Default) {
            //var stepActual = _uiState.value.currentStep

            // --- PASO 0: MOTIVO ---
            if (tipo.isNotEmpty() && _uiState.value.tipoInput != tipo) {

                //Buscar motivo en listado
                val motivo = listadoMotivosPredefinidos.find{ it.name.uppercase() == tipo.uppercase() || it.name.contains(tipo,ignoreCase = true) || tipo.contains(it.name,ignoreCase = true) }
                if (motivo != null) {
                    // Caso Especial: Excepción Inmediata sin Dirección
                    if (motivo.EsEmergencia) {
                        if (!flujoResuelto.compareAndSet(false, true)) return@launch

                        // Detenemos inmediatamente los timers y la escucha activa
                        timerJob?.cancel()
                        orquestadorJob?.cancel()

                        val numerosdom =
                            if (motivo.numeroDefault.isNotEmpty()) motivo.numeroDefault.split(",") else listOf(
                                "1"
                            )
                        val calledom =
                            if (motivo.calleDefault.isNotEmpty()) motivo.calleDefault else "Administracion"

                        numerosdom.forEach { numero ->
                            _uiState.update {
                                it.copy(
                                    tipoInput = motivo.name,
                                    motivoInput = motivo,
                                    calleInput = calledom,
                                    numeroInput = numero,
                                    conductorInput = "SERVICIO PÚBLICO / EMERGENCIA",
                                    descripcionInput = "Ingreso Exprés: $motivo",
                                    status = "AUTORIZADO"
                                )
                            }
                            // Guardamos directo sin pedir confirmaciones
                            ejecutarGuardadoTransaccionalFinal(_uiState.value)
                        }
                        viewModelScope.launch(Dispatchers.Main) {
                            // 🟢 POP-UP VERDE: Acceso Autorizado con Destino Explicitado
                            _whatsappStatus.value = WhatsappAuthStatus.Autorizado
                            if(esModoSalida) {
                                geminiVoiceAssistant.forzarLocucionPorAltavoz("Hasta luego")
                                _uiState.update { it.copy(lblTopMensaje = "AUTORIZADO - Hasta luego") }
                            }else {
                                geminiVoiceAssistant.forzarLocucionPorAltavoz("ACCESO AUTORIZADO - BIENVENIDO")
                                _uiState.update { it.copy(lblTopMensaje = "ACCESO AUTORIZADO - BIENVENIDO") }
                            }
                            delay(5000)
                            reiniciarAsistenteCompleto()
                            return@launch // Terminación inmediata del flujo
                        }
                    }
                    else{
                        //MOTIVO VALIDO
                        withContext(Dispatchers.Main) {
                            _uiState.update { it.copy(
                                tipoInput = motivo.name,
                                motivoInput = motivo
                            ) }
                        }
                        //hay domicilio default en el motivo? y esta vacio
                        if (motivo.calleDefault.isNotEmpty() && motivo.numeroDefault.isNotEmpty() && (calle.isEmpty() || numero.isEmpty())) {
                            withContext(Dispatchers.Main) {
                                _uiState.update {
                                    it.copy(
                                        calleInput = motivo.calleDefault,
                                        numeroInput = motivo.numeroDefault
                                    )
                                }
                            }
                        }
                    }
                }else {
                    withContext(Dispatchers.Main) {
                        _uiState.update { it.copy(
                            subtitulosAsistente = "🤖 No reconozco el motivo '$tipo'. Elija uno de la lista.",
                            currentStep = CaptureStep.SELECCION_MOTIVO,
                            tipoInput = "",
                            motivoInput = null
                        ) }
                    }
                    return@launch
                }

            }

            // --- PASO 1 & 2: VALIDACIÓN DE CALLE Y NÚMERO (DIRECCIÓN SIMILAR) ---
            if (calle.isNotEmpty() && numero.isNotEmpty() && (_uiState.value.calleInput != calle || _uiState.value.numeroInput != numero)) {
                // Execute your pre-compiled fuzzy matching utility method on background storage threads
                val posiblesDomiciliosSimilares: List<List<Any>> = dataRaw.getDomiciliosSimilares(calle, numero)

                withContext(Dispatchers.Main) {
                    when {
                        posiblesDomiciliosSimilares.isEmpty() -> {
                            // No matches found: Notify user over TTS and keep grid available for selection
                            geminiVoiceAssistant.forzarLocucionPorAltavoz("No me fue posible reconocer la direccion, Por favor seleccione con la direccion con los botones en pantalla.")
                            _uiState.update { it.copy(subtitulosAsistente = "Dirección no localizada. Por favor use los botones.") }
                        }
                        posiblesDomiciliosSimilares.size == 1 -> {
                            // Exact unique match verified: Extract accurate row cells cleanly
                            val matchExacto = posiblesDomiciliosSimilares[0]
                            val calleVerificada = matchExacto[0].toString()
                            val numeroVerificado = matchExacto[1].toString()

                            if (_uiState.value.motivoInput?.variosDomicilios == true) {
                                // 🚀 REGLA UNIFICADA: Interceptamos y mandamos al bucle multidireccional de paquetería
                                registrarDireccionPaqueteriaActualYPreguntar(calleVerificada, numeroVerificado)
                            } else {
                                _uiState.update {
                                    it.copy(
                                        calleInput = calleVerificada,
                                        numeroInput = numeroVerificado,
                                        //currentStep = CaptureStep.CAPTURA_NOMBRE, // Advance step automatically
                                        subtitulosAsistente = "Domicilio validado: $calleVerificada #$numeroVerificado. Ingrese Nombre."
                                    )
                                }
                            }
                            iniciarTimerInactividad()
                        }
                        posiblesDomiciliosSimilares.size > 1 -> {
                            // Multiple partial matches: Update local list cache to force activity to render selection chips
                            // Mapped from your python implementation (open_multiple_domicilios_dialog criteria)
                            val textoDomiciliosEncontrados = posiblesDomiciliosSimilares.joinToString(", ") { "${it[0]}:${it[1]}" }
                            geminiVoiceAssistant.forzarLocucionPorAltavoz("Múltiples opciones encontradas.")
                            val mensajeCompleto = "Múltiples opciones encontradas ($textoDomiciliosEncontrados). Seleccione con los botones el correcto:"
                            withContext(Dispatchers.Main) {
                                _uiState.update { current ->
                                    current.copy(
                                        subtitulosAsistente = mensajeCompleto,
                                        currentStep = CaptureStep.SELECCION_CALLE, // 🔄 Forzar el paso a captura de calle
                                        listaDomiciliosFiltrados = posiblesDomiciliosSimilares // Guardar las coincidencias para la Activity
                                    )
                                }
                                iniciarTimerInactividad()
                            }
                            // In real deployment, you re-map 'todosLosDomiciliosCache' with 'posiblesDomiciliosSimilares'
                            // to automatically mutate your grid layer to display only the matched rows.
                        }
                    }
                }
            }

            // --- PASO 3: CAPTURA DE NOMBRE VIA VOICE ASYNC ---
            if (nombre.isNotEmpty() && _uiState.value.conductorInput != nombre) {
                withContext(Dispatchers.Main) {
                    _uiState.update { it.copy(
                        conductorInput = nombre,
                        //currentStep = CaptureStep.CAPTURA_PLACA, // Advance step automatically
                        //subtitulosAsistente = "Nombre: $nombre. Ingrese su placa."
                        )
                    }
                }
            }

            // --- PASO 4: CAPTURA Y VALIDACIÓN DE PLACAS ---
            if (placa.isNotEmpty() && _uiState.value.placaInput != placa) {
                val placaSanitizada = placa.extraerPlaca().toString()
                if (placaSanitizada.length >= 3) {
                    _uiState.update { it.copy(placaInput = placaSanitizada) }
                }
            }

            // --- VERIFICAR SI REQUIRE IR A UN PASO ESPECIFICO
            // =========================================================================
            // 5. MÁQUINA DE ESTADOS REPOSITORIO: CALCULAR EL PASO SIGUIENTE CORRECTO
            // =========================================================================
            withContext(Dispatchers.Main) {
                evaluaDatosMaquinaDeEstados()
            }

        }
    }
    /** Validar palabra contra opciones */
    private fun procesarEntradaVozLocalFallback(query: String, pasoActual: CaptureStep) {
        when (pasoActual) {
            CaptureStep.SELECCION_MOTIVO -> {
                // Match forzado contra la lista del archivo .ini (tiporegistro)
                val matchMotivo = listadoMotivosPredefinidos.find { it.name.uppercase() == query.uppercase() }
                if (matchMotivo != null) {
                    _uiState.update { it.copy(subtitulosAsistente = "🤖 Motivo: $matchMotivo") }
                    seleccionarMotivo(matchMotivo.name)
                } else {
                    // Si no es un comando exacto, buscamos si la frase contiene la palabra clave
                    val coincidenciaParcial = listadoMotivosPredefinidos.find { query.uppercase().contains(it.name.uppercase()) || it.name.uppercase().contains(query.uppercase()) }
                    if (coincidenciaParcial != null) {
                        _uiState.update { it.copy(subtitulosAsistente = "🤖 Motivo: $coincidenciaParcial") }
                        seleccionarMotivo(coincidenciaParcial.name)
                    } else {
                        geminiVoiceAssistant.forzarLocucionPorAltavoz("Lo siento no reconozco ese motivo. Elija uno de la lista en pantalla.", false)
                        _uiState.update { it.copy(subtitulosAsistente = "🤖 Escucue: \"$query\"\n No reconozco ese motivo. Elija uno de la lista en pantalla.") }
                    }
                }
            }

            CaptureStep.SELECCION_CALLE -> {
                // Extraer las calles únicas dadas de alta en el condominio
                val listaCallesUnicas = todosLosDomiciliosCache.keys.toMutableList() //.map { it[0].toString() }.distinct()
                val matchCalle = listaCallesUnicas.find { it.uppercase() == query || query.uppercase().contains(it.uppercase()) || it.uppercase().contains(query.uppercase()) }

                if (matchCalle != null) {
                    _uiState.update { it.copy(subtitulosAsistente = "🤖 Calle selecionada: $matchCalle") }
                    seleccionarCalle(matchCalle)
                } else {
                    geminiVoiceAssistant.forzarLocucionPorAltavoz("Calle no localizada. Presione un botón de la rejilla.", false)
                    _uiState.update { it.copy(subtitulosAsistente = "🤖 Escucue: \"$query\"\n Calle no localizada. Presione un botón de la rejilla.") }
                }
            }

            CaptureStep.SELECCION_NUMERO -> {
                // Filtrar los números válidos en RAM que pertenecen a la calle que ya se seleccionó
                val numerosValidosParaCalle = todosLosDomiciliosCache[_uiState.value.calleInput]
                    //.filter { it[0].toString().equalsIgnoreCase(_uiState.value.calleInput) }
                    //.map { it[1].toString() }

                // Buscamos si el dictado numérico coincide con alguna de las casas existentes
                val matchNumero = numerosValidosParaCalle?.find { it.uppercase() == query.uppercase() }

                if (matchNumero != null) {
                    _uiState.update { it.copy(subtitulosAsistente = "🤖 Numero seleccionado: $matchNumero") }
                    seleccionarNumero(matchNumero)
                } else {
                    // Invocamos la función analizada de similitud para proponer aproximaciones
                    // DataRawRondin.getDomiclioSimilar(calle, numero)
                    geminiVoiceAssistant.forzarLocucionPorAltavoz("Numero inexistente. Seleccione el correcto de lista.", false)
                    _uiState.update { it.copy(subtitulosAsistente = "🤖Escucue: \"$query\"\n  Número inválido para la calle ${_uiState.value.calleInput}.") }
                }
            }

            CaptureStep.SELECCIONA_INGRESO_PREVIO -> {
                val visitasDomicilio = registroVehicularlLast7Days.filter {
                               it[3].toString().equals(_uiState.value.calleInput, ignoreCase = true)
                            && it[4].toString().equals(_uiState.value.numeroInput, ignoreCase = true)
                            && it[11].toString().isEmpty() //Sin fecha de salida
                }

                //Buscamos si el dictado coincide con alguna de las visitas
                val matchVisita = visitasDomicilio.find { it[6].toString().uppercase() == query.uppercase() }

                if (matchVisita != null) {
                    _uiState.update { it.copy(subtitulosAsistente = "🤖 Visita registrada: ${matchVisita[6]} ${matchVisita[3]}:${matchVisita[4]}") }
                    guardarPlacaYSolicitarAutorizacion(matchVisita[2].toString())
                } else {
                    geminiVoiceAssistant.forzarLocucionPorAltavoz("No coinciden con ninguna visita. Seleccione el correcto de lista.", false)
                    _uiState.update { it.copy(subtitulosAsistente = "🤖Escucue: \"$query\"\n  Ingreso previo inexistente") }
                }
            }

            CaptureStep.CONFRMAR_DOMICILIO -> {
                //Si respondio que NO etnonces hay que regresar, de otra forma continuar
                if (query.contains("NO",ignoreCase = true)){
                    confirmarDireccion("NO")
                }else if (query.contains("SI",ignoreCase = true)){
                    confirmarDireccion("SI")
                }else{
                    geminiVoiceAssistant.forzarLocucionPorAltavoz("No entendi su respuesta. Seleccione de las opciones.", false)
                    _uiState.update { it.copy(subtitulosAsistente = "🤖Escucue: \"$query\"\n  valor invalido, es SI o NO") }
                }
            }

            CaptureStep.PREGUNTA_OTRA_DIRECCION -> {
                if (query.contains("NO") || query.contains("FIN") || query.contains("TERMINAR")) {
                    _uiState.update { it.copy(subtitulosAsistente = "🤖 Finalizar captura de domicilios.") }
                    responderPreguntaOtraDireccion(quiereOtra = false)
                } else if (query.contains("SI") || query.contains("OTRA") || query.contains("MAS")) {
                    _uiState.update { it.copy(subtitulosAsistente = "🤖 Siguiente dirección.") }
                    responderPreguntaOtraDireccion(quiereOtra = true)
                } else {
                    geminiVoiceAssistant.forzarLocucionPorAltavoz("No entendí su respuesta. Indique si viene a otra dirección, sí o no.", false)
                }
            }

            CaptureStep.CAPTURA_NOMBRE -> {
                // En el paso del nombre no podemos forzar un catálogo.
                // Absorber el texto transcrito directamente de la voz limpia como el nombre del conductor
                val nombreLimpio = query.replace(Regex("[^a-zA-Z\\s]"), "").trim()
                if (nombreLimpio.length > 2) {
                    _uiState.update { it.copy(subtitulosAsistente = "🤖 Nombre: $nombreLimpio") }
                    guardarNombreYPasarAPlacas(nombreLimpio)
                } else {
                    geminiVoiceAssistant.forzarLocucionPorAltavoz("El nombre parece muy corto. Repítalo o use el teclado.", false)
                    _uiState.update { it.copy(subtitulosAsistente = "🤖 El nombre parece muy corto. Repítalo o use el teclado.") }
                }
            }

            CaptureStep.CAPTURA_PLACA -> {
                // Sanitizar la matrícula eliminando guiones o espacios dictados por error
                val placaLimpia = query.extraerPlaca().toString()

                // Expresión de nomenclatura nacional: Validar que contenga estructura alfanumérica mínima
                if (placaLimpia.length >= 3) {
                    _uiState.update { it.copy(
                        subtitulosAsistente = "🤖 Placa validada correctamente por voz.",
                        placaInput = placaLimpia ,
                        lblTopMensaje = "SOLICITANDO AUTORIZACION... espere un poco"
                    ) }
                    ejecutarFiltrosDeSeguridadCompleto()
                } else {
                    geminiVoiceAssistant.forzarLocucionPorAltavoz("Formato de placa inválido. Digítela manualmente.", false)
                    _uiState.update { it.copy(subtitulosAsistente = "🤖 Escucue: \"$query\"\n Formato de placa inválido. Digítela manualmente.") }
                }
            }

            else -> {}
        }
    }

    // Función utilitaria de extensión rápida para comparar strings ignorando mayúsculas
    private fun String.equalsIgnoreCase(other: String): Boolean {
        return this.lowercase() == other.lowercase()
    }

    override fun onCleared() {
        super.onCleared()
        // Anti-memory leak rule: Clear callback reference when the current view session is destroyed
        val app = getApplication<Application>() as RondyApplication
        app.registroCallbackActivo = null
    }
}