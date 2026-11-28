package com.larangel.rondyaccesos.ui

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.larangel.rondyaccesos.R
import com.larangel.rondyaccesos.RondyApplication
import com.larangel.rondyaccesos.databinding.ActivityVigilanteConfigBinding
import com.larangel.rondyaccesos.models.MySettings
import com.larangel.rondyaccesos.models.SateliteMode
import com.larangel.rondyaccesos.caseta.CasetaCentralActivity
import com.larangel.rondyaccesos.common.ConmutadorManager
import com.larangel.rondyaccesos.common.DoorController
import com.larangel.rondyaccesos.common.UCMCallManager
import com.larangel.rondyaccesos.salida.SalidaVehicularActivity
import com.larangel.rondyaccesos.salida.SalidaPeatonalActivity
import com.larangel.rondyaccesos.vehicular.IngresoVehicularActivity
import com.larangel.rondyaccesos.vehicular.DescubrimientoCamarasActivity
import com.larangel.rondyaccesos.peatonal.IngresoPeatonalActivity
import com.larangel.rondyaccesos.utils.telefonoParaTwilio
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Credentials
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.collections.component1
import kotlin.collections.component2

class VigilanteConfigActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVigilanteConfigBinding
    private lateinit var mySettings: MySettings
    private lateinit var doorController: DoorController // Nueva instancia centralizada
    private val networkManager by lazy { (application as RondyApplication).networkManager }
    private var btnRoles: Map<Button, SateliteMode> = emptyMap()
    private lateinit var UCMControler: UCMCallManager
    private lateinit var TiwiloControler: ConmutadorManager
    //private val httpClient = OkHttpClient()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVigilanteConfigBinding.inflate(layoutInflater)
        setContentView(binding.root)

        mySettings = MySettings(this)
        doorController = DoorController(this)

        observeLogs()
        setupUI()
        loadSavedConfig()

    }

    private fun setupUI() {
        // --- SELECCIÓN DE ROL ---
        btnRoles = mapOf(
            binding.btnConfigCaseta to SateliteMode.CASETA,
            binding.btnConfigIngresoVehicular to SateliteMode.INGRESO_VEHICULAR,
            binding.btnConfigIngresoPeatonal to SateliteMode.INGRESO_PEATONAL,
            binding.btnConfigSalidaVehicular to SateliteMode.SALIDA_VEHICULAR,
            binding.btnConfigSalidaPeatonal to SateliteMode.SALIDA_PEATONAL
        )

        btnRoles.forEach { (btn, modo) ->
            btn.setOnClickListener {
                marcarBotonSeleccionado(btn)
                registrarSatélite(modo)
                // Aquí podrías decidir si arrancar de inmediato o esperar a que el usuario termine la config
            }
        }

        // --- SELECTOR DE TIPO DE PUERTA ---
        binding.rgDoorType.setOnCheckedChangeListener { _, checkedId ->
            binding.layoutHttpFields.visibility = if (checkedId == R.id.rbHttp) View.VISIBLE else View.GONE
            binding.layoutDahuaFields.visibility = if (checkedId == R.id.rbDahua) View.VISIBLE else View.GONE
            mySettings.saveString("DOOR_CONTROL_TYPE", if (checkedId == R.id.rbHttp) "HTTP" else "DAHUA")
        }

        // --- HTTP CONFIG ---
        binding.btnTestHttp.text = "Test y Guardar HTTP"
        binding.btnTestHttp.setOnClickListener {
            val urlOpen = binding.etUrlOpen.text.toString()
            val urlClose = binding.etUrlClose.text.toString() // Asegúrate de tener este ID en tu XML

            networkManager.logToConsole("ConfigTest", "HTTP Test -> Enviando URLs [Open: $urlOpen, Close: $urlClose]")
            lifecycleScope.launch {
                val result = doorController.ejecutarPulsadorHttp(urlOpen, urlClose)
                result.onSuccess {
                    val urlpush = "{ \"abrir\": \"$urlOpen\", \"cerrar\": \"$urlClose\" }"
                    val currentMode = mySettings.getString("SATELITE_NODE_MODE", "")
                    if (currentMode == SateliteMode.INGRESO_VEHICULAR.name)
                        mySettings.saveString("URL_PUSH_INGRESO_VEHICULO", urlpush)
                    if (currentMode == SateliteMode.SALIDA_VEHICULAR.name)
                        mySettings.saveString("URL_PUSH_SALIDA_VEHICULO", urlpush)
                    networkManager.logToConsole("ConfigTest", "✅ HTTP Test exitoso y guardado correctamente.")
                    Toast.makeText(this@VigilanteConfigActivity, "✅ Guardado correctamente", Toast.LENGTH_SHORT).show()
                }.onFailure {
                    networkManager.logToConsole("ConfigTest", "❌ HTTP Test fallido: ${it.message}")
                    Toast.makeText(this@VigilanteConfigActivity, "❌ Error: ${it.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        // --- LÓGICA DAHUA ---
        binding.btnDahuaConnect.setOnClickListener {
            val ip = binding.etDahuaIp.text.toString()
            val user = binding.etDahuaUser.text.toString()
            val pass = binding.etDahuaPass.text.toString()

            networkManager.logToConsole("ConfigTest", "Dahua Connect -> Conectando a IP: $ip, User: $user...")
            lifecycleScope.launch {
                val result = doorController.obtenerPuertasDahua(ip, user, pass)
                result.onSuccess { canales ->
                    val adapter = ArrayAdapter(this@VigilanteConfigActivity, android.R.layout.simple_spinner_dropdown_item, canales.map { "Canal $it" })
                    binding.spDahuaDoors.adapter = adapter
                    binding.spDahuaDoors.visibility = View.VISIBLE
                    binding.btnTestDahua.visibility = View.VISIBLE
                    // Al cargar nuevas puertas, el botón de test se habilita
                    binding.btnTestDahua.isEnabled = true
                    networkManager.logToConsole("ConfigTest", "✅ Dahua Conectado. Canales encontrados: $canales")

                }.onFailure {
                    Log.e("DahuaConnect", "Error al conectarse a Dahua: ${it}")
                    networkManager.logToConsole("ConfigTest", "❌ Dahua Conexión Fallida: ${it.message}")
                    Toast.makeText(this@VigilanteConfigActivity, "Error Dahua: ${it.message}", Toast.LENGTH_LONG).show()
                }
            }

            //conectarYLeerPuertasDahua(ip, user, pass)
        }

        // --- LÓGICA DE TEST DAHUA ---
        binding.btnTestDahua.text = "Test y Guardar Dahua"
        binding.btnTestDahua.setOnClickListener {
            val selected = binding.spDahuaDoors.selectedItem?.toString()?.substringAfter(" ") ?: ""
            if (selected.isEmpty()) return@setOnClickListener
            val ip = binding.etDahuaIp.text.toString()
            val user = binding.etDahuaUser.text.toString()
            val pass = binding.etDahuaPass.text.toString()

            networkManager.logToConsole("ConfigTest", "Dahua Test Door -> Ejecutando apertura en canal: $selected (IP: $ip)")
            lifecycleScope.launch {
                val result = doorController.ejecutarAperturaDahua(ip, user, pass, selected)
                result.onSuccess {
                    mySettings.saveString("DAHUA_IP", ip)
                    mySettings.saveString("DAHUA_USER", user)
                    mySettings.saveString("DAHUA_PASS", pass)
                    mySettings.saveString("DAHUA_SELECTED_DOOR_CHAN", selected)
                    actualizarTextoPuertaActual(selected)
                    networkManager.logToConsole("ConfigTest", "✅ Apertura Dahua exitosa en canal $selected y guardado.")
                    Toast.makeText(this@VigilanteConfigActivity, "✅ Dahua Guardado", Toast.LENGTH_SHORT).show()
                }.onFailure {
                    networkManager.logToConsole("ConfigTest", "❌ Apertura Dahua fallida: ${it.message}")
                    Toast.makeText(this@VigilanteConfigActivity, "❌ Test Fallido: ${it.message}", Toast.LENGTH_SHORT).show()
                }
            }
//            val selectedItem = binding.spDahuaDoors.selectedItem?.toString() ?: ""
//            if (selectedItem.isEmpty()) return@setOnClickListener
//
//            // Extraer el número de canal (Ej: "Puerta Canal 1" -> "1")
//            val canalId = selectedItem.substringAfterLast(" ")
//
//            val ip = binding.etDahuaIp.text.toString()
//            val user = binding.etDahuaUser.text.toString()
//            val pass = binding.etDahuaPass.text.toString()
//
//            abrirPuertaDahua(ip, user, pass, canalId, selectedItem)
        }

        // --- LOGICA IVR ---
        binding.rgIVRType.setOnCheckedChangeListener { _, checkedId ->
            binding.layoutUCMFields.visibility = if (checkedId == R.id.rbUCM) View.VISIBLE else View.GONE
            binding.layoutTwilioFields.visibility = if (checkedId == R.id.rbTwilio) View.VISIBLE else View.GONE
            mySettings.saveString("IVR_CONTROL_TYPE", if (checkedId == R.id.rbUCM) "UCM" else "TIWILO")
        }
        binding.btnUCMTest.setOnClickListener{
            val selected = binding.spUCMTest.selectedItem?.toString()?.substringAfter(" ") ?: ""
            if (selected.isEmpty()) return@setOnClickListener
            val ip = binding.etUCMIp.text.toString()
            val port = binding.etUCMPortAMI.text.toString()
            val user = binding.etUCMUserAMI.text.toString()
            val pass = binding.etUCMPassAMI.text.toString()
            val ext = binding.etUCMExtIVR.text.toString()
            val telefono = binding.etUCMTelefonoTest.text.toString()

            networkManager.logToConsole("ConfigTest", "UCM Test -> Iniciando llamada AMI -> IP: $ip:$port, Ext: $ext, Destino: $telefono")
            lifecycleScope.launch {
                UCMControler = UCMCallManager(ip,port.toInt(),user,pass,ext)
                val result = UCMControler.enviarSolicitudAcceso(telefono,"NombrePrueba","Paqueteria")
                if (result.status != "") {
                    mySettings.saveString("UCM_IP", ip)
                    mySettings.saveString("UCM_PUERTO_AMI", port)
                    mySettings.saveString("UCM_USR_AMI", user)
                    mySettings.saveString("UCM_PSS_AMI", pass)
                    mySettings.saveString("UCM_IVR_EXT", ext)
                    mySettings.saveString("IVR_CONTROL_TYPE", selected)
                    networkManager.logToConsole("ConfigTest", "UCM Test Resultado -> Status: ${result.status}, Detalles: ${result.detalles}")
                    Toast.makeText(this@VigilanteConfigActivity, "✅ UCM Guardado resultado: ${result.status} msg:${result.detalles}", Toast.LENGTH_LONG).show()
                }else {
                    networkManager.logToConsole("ConfigTest", "❌ UCM Test Fallido: $result")
                    Toast.makeText(this@VigilanteConfigActivity, "❌ Test Fallido: ${result}", Toast.LENGTH_SHORT).show()
                }
            }
        }
        binding.btnTwilioTest.setOnClickListener{
            val selected = binding.spTwilioTest.selectedItem?.toString()?.substringAfter(" ") ?: ""
            if (selected.isEmpty()) return@setOnClickListener
            val sid = binding.etTwilioAccountSid.text.toString()
            val token = binding.etTwilioToken.text.toString()
            val urlflow = binding.etTwilioUrlFlow.text.toString()
            val telefono = binding.etTwilioTelefono.text.toString()

            networkManager.logToConsole("ConfigTest", "Twilio Test -> Disparando flujo -> URL: $urlflow, Destino: $telefono")
            lifecycleScope.launch {
                val telTO = telefono.telefonoParaTwilio()
                if (telTO.isEmpty()) {
                    networkManager.logToConsole("ConfigTest", "❌ Twilio Test Fallido: Teléfono incorrecto")
                    Toast.makeText(this@VigilanteConfigActivity, "❌ Test Fallido: Telefono Incorrecto", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val client = OkHttpClient()
                val formBody = FormBody.Builder()
                    .add("To", "523310717735") // Teléfono del condómino extraído de row[2]
                    .add("From", telefono) // Tu número comprado en Twilio
                    .add("Parameters", "{\"calle\":\"CallePrueba\", \"numero\":\"99\", \"conductor\":\"PRUEBA\",\"motivo\":\"Visita\"}")
                    .build()
                val request = Request.Builder()
                    .url(urlflow)
                    .addHeader("Authorization", Credentials.basic(sid, token))
                    .post(formBody)
                    .build()
                withContext(Dispatchers.IO) {
                    try {
                        val response = client.newCall(request).execute()
                        if (!response.isSuccessful) {
                            Log.e("TwilioIVR", "Error al disparar flujo: ${response.code}")
                            networkManager.logToConsole("ConfigTest", "❌ Twilio Test Error al disparar flujo: Código ${response.code}")
                            Toast.makeText(this@VigilanteConfigActivity, "❌ Test Fallido Error al disparar flujo: ${response.code}", Toast.LENGTH_LONG).show()
                        }else{
                            mySettings.saveString("TWILIO_ACCOUNT_SID", sid)
                            mySettings.saveString("TWILIO_TOKEN", token)
                            mySettings.saveString("TWILIO_URL_FLOW", urlflow)
                            mySettings.saveString("TWILIO_TELEFONO", telefono)
                            mySettings.saveString("IVR_CONTROL_TYPE", selected)
                            networkManager.logToConsole("ConfigTest", "✅ Twilio Test Exitoso: ${response}")
                            Toast.makeText(this@VigilanteConfigActivity, "✅ UCM Guardado resultado: ${response} ", Toast.LENGTH_LONG).show()
                        }
                    } catch (e: Exception) {
                        networkManager.logToConsole("ConfigTest", "❌ Twilio Test Excepción de red: ${e.message}")
                        Toast.makeText(this@VigilanteConfigActivity, "❌ Test Fallido Excepción de red al llamar a Twilio: ${e.message}", Toast.LENGTH_LONG).show()
                        Log.e("TwilioIVR", "Excepción de red al llamar a Twilio: ${e.message}")
                    }
                }

            }
        }

        binding.btnBuscarAmigosRED.setOnClickListener {
            lifecycleScope.launch { networkManager.realizarHandshakeInicial(force = true) }
        }

        // --- CÁMARAS DE PLACAS (ANPR) ---
        binding.btnBuscarIngreso.setOnClickListener {
            val intent = Intent(this, DescubrimientoCamarasActivity::class.java).apply {
                putExtra("TARGET_CAMERA", "INGRESO")
            }
            startActivity(intent)
        }

        binding.btnBuscarSalida.setOnClickListener {
            val intent = Intent(this, DescubrimientoCamarasActivity::class.java).apply {
                putExtra("TARGET_CAMERA", "SALIDA")
            }
            startActivity(intent)
        }

        binding.btnGuardarCamaras.setOnClickListener {
            val user = binding.etRstpUser.text.toString()
            val pass = binding.etRstpPass.text.toString()
            mySettings.saveString("RSTP_USER", user)
            mySettings.saveString("RSTP_PASS", pass)

            val ipIn = binding.etIpIngreso.text.toString()
            val portIn = binding.etPortIngreso.text.toString().ifEmpty { "554" }
            val streamIn = binding.etStreamIngreso.text.toString().ifEmpty { "stream2" }
            val jsonIn = "{\"ip\":\"$ipIn\",\"port\":\"$portIn\",\"stream\":\"$streamIn\"}"
            mySettings.saveString("URL_CAMARA_PLACAS_INGRESO", jsonIn)

            val ipOut = binding.etIpSalida.text.toString()
            val portOut = binding.etPortSalida.text.toString().ifEmpty { "554" }
            val streamOut = binding.etStreamSalida.text.toString().ifEmpty { "stream2" }
            val jsonOut = "{\"ip\":\"$ipOut\",\"port\":\"$portOut\",\"stream\":\"$streamOut\"}"
            mySettings.saveString("URL_CAMARA_PLACAS_SALIDA", jsonOut)

            networkManager.logToConsole("ConfigTest", "✅ Configuración de cámaras de placas guardada correctamente.")
            Toast.makeText(this, "✅ Cámaras Guardadas", Toast.LENGTH_SHORT).show()
        }

        binding.btnTestCamaras.setOnClickListener {
            val ipIn = binding.etIpIngreso.text.toString()
            val portIn = binding.etPortIngreso.text.toString().toIntOrNull() ?: 554
            val ipOut = binding.etIpSalida.text.toString()
            val portOut = binding.etPortSalida.text.toString().toIntOrNull() ?: 554

            networkManager.logToConsole("ConfigTest", "Test Conexión Cámaras de Placas...")
            lifecycleScope.launch(Dispatchers.IO) {
                if (ipIn.isNotEmpty()) {
                    try {
                        val socket = Socket()
                        socket.connect(java.net.InetSocketAddress(ipIn, portIn), 2000)
                        socket.close()
                        networkManager.logToConsole("ConfigTest", "✅ Ingreso: Puerto $portIn abierto en IP $ipIn")
                    } catch (e: Exception) {
                        networkManager.logToConsole("ConfigTest", "❌ Ingreso: No se pudo conectar a $ipIn:$portIn (${e.message})")
                    }
                } else {
                    networkManager.logToConsole("ConfigTest", "⚠️ Ingreso: IP vacía, omitiendo test.")
                }

                if (ipOut.isNotEmpty()) {
                    try {
                        val socket = Socket()
                        socket.connect(java.net.InetSocketAddress(ipOut, portOut), 2000)
                        socket.close()
                        networkManager.logToConsole("ConfigTest", "✅ Salida: Puerto $portOut abierto en IP $ipOut")
                    } catch (e: Exception) {
                        networkManager.logToConsole("ConfigTest", "❌ Salida: No se pudo conectar a $ipOut:$portOut (${e.message})")
                    }
                } else {
                    networkManager.logToConsole("ConfigTest", "⚠️ Salida: IP vacía, omitiendo test.")
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        loadSavedConfig()
    }

    private fun observeLogs() {
        lifecycleScope.launch {
            networkManager.consoleLogs.collectLatest { logs ->
                // Unir los logs con saltos de línea
                binding.txtConsole.text = logs.joinToString("\n")

                // Auto-scroll hacia abajo
                binding.scrollConsole.post {
                    binding.scrollConsole.fullScroll(View.FOCUS_DOWN)
                }
            }
        }
    }

    private fun loadSavedConfig() {
        binding.etRstpUser.setText(mySettings.getString("RSTP_USER", "admin"))
        binding.etRstpPass.setText(mySettings.getString("RSTP_PASS", ""))

        val jsonIngreso = mySettings.getJson("URL_CAMARA_PLACAS_INGRESO")
        binding.etIpIngreso.setText(jsonIngreso["ip"]?.jsonPrimitive?.content ?: "")
        binding.etPortIngreso.setText(jsonIngreso["port"]?.jsonPrimitive?.content ?: "554")
        binding.etStreamIngreso.setText(jsonIngreso["stream"]?.jsonPrimitive?.content ?: "stream2")

        val jsonSalida = mySettings.getJson("URL_CAMARA_PLACAS_SALIDA")
        binding.etIpSalida.setText(jsonSalida["ip"]?.jsonPrimitive?.content ?: "")
        binding.etPortSalida.setText(jsonSalida["port"]?.jsonPrimitive?.content ?: "554")
        binding.etStreamSalida.setText(jsonSalida["stream"]?.jsonPrimitive?.content ?: "stream2")

        // Cargar Modo de Satélite actual y pintar el botón
        val currentMode = mySettings.getString("SATELITE_NODE_MODE", "")
        if (currentMode.isNotEmpty()) {
            // Lógica para encontrar el botón y marcarlo (puedes usar un TAG en el XML)
            btnRoles.forEach { (btn, modo) ->
                if (modo.name == currentMode) {
                    marcarBotonSeleccionado(btn)
                    return@forEach
                }
            }
        }

        // Cargar Tipo de Control
        val doorType = mySettings.getString("DOOR_CONTROL_TYPE", "HTTP")
        if (doorType == "HTTP") {
            binding.rbHttp.isChecked = true
        } else {
            binding.rbDahua.isChecked = true
            binding.etDahuaIp.setText(mySettings.getString("DAHUA_IP", ""))
            binding.etDahuaUser.setText(mySettings.getString("DAHUA_USER", ""))
            // Mostrar puerta actual configurada
            val puertaActual = mySettings.getString("DAHUA_SELECTED_DOOR_CHAN", "")
            if (puertaActual.isNotEmpty()) {
                actualizarTextoPuertaActual(puertaActual)
                binding.btnTestDahua.visibility = View.VISIBLE
                binding.btnTestDahua.isEnabled = true
            }
        }

        if (currentMode == SateliteMode.INGRESO_VEHICULAR.name) {
            val urlpush= mySettings.getJson("URL_PUSH_INGRESO_VEHICULO")
            binding.etUrlOpen.setText(urlpush["abrir"]?.jsonPrimitive?.content )
            binding.etUrlClose.setText(urlpush["cerrar"]?.jsonPrimitive?.content)
        }
        if (currentMode == SateliteMode.SALIDA_VEHICULAR.name) {
            val urlpush= mySettings.getJson("URL_PUSH_SALIDA_VEHICULO")
            binding.etUrlOpen.setText(urlpush["abrir"]?.jsonPrimitive?.content )
            binding.etUrlClose.setText(urlpush["cerrar"]?.jsonPrimitive?.content)
        }

        //Cargar tipo de IVR
        val IVRType = mySettings.getString("IVR_CONTROL_TYPE", "UCM")
        if (IVRType == "UCM") {
            binding.rbUCM.isChecked = true
            binding.etUCMIp.setText(mySettings.getString("UCM_IP", ""))
            binding.etUCMPortAMI.setText(mySettings.getString("UCM_PUERTO_AMI", ""))
            binding.etUCMUserAMI.setText(mySettings.getString("UCM_USR_AMI", ""))
            binding.etUCMPassAMI.setText(mySettings.getString("UCM_PSS_AMI", ""))
            binding.etUCMExtIVR.setText(mySettings.getString("UCM_IVR_EXT", ""))
        } else {
            binding.rbTwilio.isChecked = true
            binding.etTwilioAccountSid.setText(mySettings.getString("TWILIO_ACCOUNT_SID", ""))
            binding.etTwilioToken.setText(mySettings.getString("TWILIO_TOKEN", ""))
            binding.etTwilioUrlFlow.setText(mySettings.getString("TWILIO_URL_FLOW", ""))
            binding.etTwilioTelefono.setText(mySettings.getString("TWILIO_TELEFONO", ""))
        }

    }
    private fun actualizarTextoPuertaActual(canal: String) {
        // Suponiendo que tienes un TextView para esto
        binding.txtPuertaConfiguradaInfo.text = "Puerta Actual: Canal $canal"
        binding.txtPuertaConfiguradaInfo.setTextColor(getColor(android.R.color.holo_green_dark))
    }
    private fun marcarBotonSeleccionado(boton: Button) {
        // Resetear otros botones (esto es mejor hacerlo con un List de botones)
        val listaBotones = listOf(binding.btnConfigCaseta, binding.btnConfigIngresoVehicular, binding.btnConfigIngresoPeatonal, binding.btnConfigSalidaVehicular, binding.btnConfigSalidaPeatonal)
        listaBotones.forEach {
            it.setBackgroundColor(getColor(android.R.color.transparent))
            it.setTextColor(getColor(R.color.black)) // Tu color primario
        }
        // Resaltar seleccionado
        boton.setBackgroundColor(getColor(R.color.black))
        boton.setTextColor(getColor(android.R.color.white))
    }
//    private fun conectarYLeerPuertasDahua(ip: String, user: String, pass: String) {
//        val url = "http://$ip/cgi-bin/accessControl.cgi?action=getDoorList"
//
//        lifecycleScope.launch(Dispatchers.IO) {
//            try {
//                // 1. PRIMER INTENTO (Esperamos un 401)
//                val request = Request.Builder().url(url).build()
//                httpClient.newCall(request).execute().use { response ->
//
//                    if (response.code == 401) {
//                        val authHeader = response.header("WWW-Authenticate")
//                        if (authHeader != null && authHeader.contains("Digest")) {
//
//                            // 2. REINTENTO: Calculamos el Digest y volvemos a enviar
//                            val digestHeader = DahuaDigestHelper.calculateDigest(
//                                authHeader, user, pass, "GET", "/cgi-bin/accessControl.cgi?action=getDoorList"
//                            )
//
//                            val authenticatedRequest = Request.Builder()
//                                .url(url)
//                                .addHeader("Authorization", digestHeader)
//                                .build()
//
//                            httpClient.newCall(authenticatedRequest).execute().use { authResponse ->
//                                if (authResponse.isSuccessful) {
//                                    val body = authResponse.body?.string() ?: ""
//                                    procesarRespuestaPuertasDahua(body)
//                                } else {
//                                    showToast("Error tras autenticar: ${authResponse.code}")
//                                }
//                            }
//                        }
//                    } else if (response.isSuccessful) {
//                        // Por si acaso no tuviera seguridad activada
//                        procesarRespuestaPuertasDahua(response.body?.string() ?: "")
//                    }
//                }
//
//            } catch (e: Exception) {
//                withContext(Dispatchers.Main) { Toast.makeText(this@VigilanteConfigActivity, "Error Dahua: ${e.message}", Toast.LENGTH_LONG).show() }
//            }
//        }
//    }
//    private suspend fun procesarRespuestaPuertasDahua(responseBody: String) {
//        // Dahua suele responder en texto plano tipo: list.Channels[0]=1 \n list.Channels[1]=2
//        // Vamos a extraer los números de canal
//        val canales = mutableListOf<String>()
//        val lines = responseBody.split("\n")
//        lines.forEach { line ->
//            if (line.contains("Channels[")) {
//                val canal = line.substringAfter("=").trim()
//                if (canal.isNotEmpty()) canales.add("Puerta Canal $canal")
//            }
//        }
//
//        withContext(Dispatchers.Main) {
//            if (canales.isEmpty()) {
//                showToast("No se encontraron puertas en el controlador")
//            } else {
//                val adapter = ArrayAdapter(this@VigilanteConfigActivity, android.R.layout.simple_spinner_dropdown_item, canales)
//                binding.spDahuaDoors.adapter = adapter
//                binding.spDahuaDoors.visibility = View.VISIBLE
//                binding.btnTestDahua.visibility = View.VISIBLE
//                showToast("Puertas detectadas: ${canales.size}")
//            }
//        }
//    }
//    private fun abrirPuertaDahua(ip: String, user: String, pass: String, canal: String, nombrePuerta: String) {
//        // La acción para abrir es openDoor y requiere el parámetro channel
//        val path = "/cgi-bin/accessControl.cgi?action=openDoor&channel=$canal"
//        val url = "http://$ip$path"
//
//        lifecycleScope.launch(Dispatchers.IO) {
//            try {
//                // 1. PRIMER INTENTO (Sin credenciales)
//                val request = Request.Builder().url(url).build()
//                httpClient.newCall(request).execute().use { response ->
//
//                    if (response.code == 401) {
//                        val authHeader = response.header("WWW-Authenticate")
//                        if (authHeader != null && authHeader.contains("Digest")) {
//
//                            // 2. SEGUNDO INTENTO (Con Digest Auth)
//                            val digestHeader = DahuaDigestHelper.calculateDigest(
//                                authHeader, user, pass, "GET", path
//                            )
//
//                            val authenticatedRequest = Request.Builder()
//                                .url(url)
//                                .addHeader("Authorization", digestHeader)
//                                .build()
//
//                            httpClient.newCall(authenticatedRequest).execute().use { authResponse ->
//                                if (authResponse.isSuccessful) {
//                                    // 3. GUARDAR EN CACHE SI ES EXITOSO
//                                    mySettings.saveString("DAHUA_SELECTED_DOOR_NAME", nombrePuerta)
//                                    mySettings.saveString("DAHUA_SELECTED_DOOR_CHAN", canal)
//
//                                    showToast("✅ Apertura exitosa: $nombrePuerta")
//                                } else {
//                                    showToast("❌ Error Dahua: ${authResponse.code}")
//                                }
//                            }
//                        }
//                    } else if (response.isSuccessful) {
//                        showToast("✅ Apertura exitosa (Sin Auth)")
//                    }
//                }
//            } catch (e: Exception) {
//                showToast("❌ Error de red: ${e.message}")
//            }
//        }
//    }

    private suspend fun showToast(message: String) {
        withContext(Dispatchers.Main) {
            Toast.makeText(this@VigilanteConfigActivity, message, Toast.LENGTH_SHORT).show()
        }
    }

//    private fun probarPulsadorHttp(url: String) {
//        if (url.isEmpty()) {
//            Toast.makeText(this, "La URL está vacía", Toast.LENGTH_SHORT).show()
//            return
//        }
//
//        // Asegurar que la URL tenga protocolo
//        val finalUrl = if (!url.startsWith("http")) "http://$url" else url
//        mySettings.saveString("URL_OPEN", finalUrl)
//
//        lifecycleScope.launch(Dispatchers.IO) {
//            try {
//                // Usando Request.Builder como solicitaste
//                val request = Request.Builder()
//                    .url(finalUrl)
//                    .build()
//
//                httpClient.newCall(request).execute().use { response ->
//                    val isSuccessful = response.isSuccessful
//                    withContext(Dispatchers.Main) {
//                        if (isSuccessful) {
//                            Toast.makeText(this@VigilanteConfigActivity, "✅ Comando enviado con éxito", Toast.LENGTH_SHORT).show()
//                        } else {
//                            Toast.makeText(this@VigilanteConfigActivity, "⚠️ Error del servidor: ${response.code}", Toast.LENGTH_SHORT).show()
//                        }
//                    }
//                }
//            } catch (e: Exception) {
//                withContext(Dispatchers.Main) {
//                    Toast.makeText(this@VigilanteConfigActivity, "❌ Error de conexión: ${e.message}", Toast.LENGTH_LONG).show()
//                }
//            }
//        }
//    }

    private fun registrarSatélite(modo: SateliteMode) {
        mySettings.saveString("SATELITE_NODE_MODE", modo.name)
        Toast.makeText(this, "Modo ${modo.name} guardado", Toast.LENGTH_SHORT).show()

        when (modo) {
            SateliteMode.CASETA -> {
                startActivity(Intent(this, CasetaCentralActivity::class.java))
                finish()
            }
            SateliteMode.INGRESO_VEHICULAR -> {
                mySettings.saveString("MODO_OPERACION", "INGRESO")
                startActivity(Intent(this, IngresoVehicularActivity::class.java))
                finish()
            }
            SateliteMode.INGRESO_PEATONAL -> {
                mySettings.saveString("MODO_OPERACION", "INGRESO")
                startActivity(Intent(this, IngresoPeatonalActivity::class.java))
                finish()
            }
            SateliteMode.SALIDA_VEHICULAR -> {
                mySettings.saveString("MODO_OPERACION", "SALIDA")
                startActivity(Intent(this, IngresoVehicularActivity::class.java))
                finish()
            }
            SateliteMode.SALIDA_PEATONAL -> {
                mySettings.saveString("MODO_OPERACION", "SALIDA")
                startActivity(Intent(this, IngresoPeatonalActivity::class.java))
                finish()
            }
            else -> {
                Toast.makeText(this, "Modo no soportado", Toast.LENGTH_SHORT).show()
            }
        }
    }

}


//object DahuaDigestHelper {
//    fun calculateDigest(authHeader: String, user: String, pass: String, method: String, uri: String): String {
//        val params = authHeader.replace("Digest ", "").split(",").associate {
//            val pair = it.trim().split("=")
//            pair[0] to pair[1].replace("\"", "")
//        }
//
//        val realm = params["realm"] ?: ""
//        val nonce = params["nonce"] ?: ""
//        val qop = params["qop"] ?: "auth"
//        val nc = "00000001"
//        val cnonce = "0a4f113b" // Valor aleatorio cualquiera
//
//        val ha1 = md5("$user:$realm:$pass")
//        val ha2 = md5("$method:$uri")
//        val response = md5("$ha1:$nonce:$nc:$cnonce:$qop:$ha2")
//
//        return "Digest username=\"$user\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$uri\", qop=$qop, nc=$nc, cnonce=\"$cnonce\", response=\"$response\""
//    }
//
//    private fun md5(input: String): String {
//        val md = MessageDigest.getInstance("MD5")
//        return md.digest(input.toByteArray()).joinToString("") { "%02x".format(it) }
//    }
//}