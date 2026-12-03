package com.larangel.rondyaccesos.vehicular

import android.graphics.*
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.larangel.rondyaccesos.R
import com.larangel.rondyaccesos.RondyApplication
import com.larangel.rondyaccesos.models.MySettings
import com.larangel.rondyaccesos.models.sockets.RondyNetworkManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.withPermit
import java.net.InetSocketAddress
import java.net.Socket
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer

class DescubrimientoCamarasActivity : AppCompatActivity() {

    private lateinit var txtSubred: EditText
    private lateinit var btnEscanear: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var gridView: GridView

    private val listaUrlsEncontradas = mutableListOf<String>()
    private val listaCamarasAdapterData = mutableListOf<Pair<String, Bitmap>>()
    private lateinit var adapter: CamarasGridAdapter
    private lateinit var mySettings: MySettings
    private val networkManager by lazy { (application as RondyApplication).networkManager }

    private var miIp: String = ""

    private val sufijosStreamsProbar = listOf(
        "stream1",
        "stream2",
        "h264_vga.sdp",
        "cam/realmonitor?channel=1&subtype=0",
        "cam/realmonitor?channel=1&subtype=1",
        "stream",
        "Preview_01_main"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_descubrimiento_camaras)

        mySettings = MySettings(this)
        observeLogs()

        txtSubred = findViewById(R.id.txtSubredEscaneo)
        btnEscanear = findViewById(R.id.btnIniciarEscaneoLan)
        progressBar = findViewById(R.id.progressEscaneo)
        gridView = findViewById(R.id.gridViewCamarasLocalizadas)

        adapter = CamarasGridAdapter()
        gridView.adapter = adapter

        cargarCamarasDesdeCacheExistente()

        btnEscanear.setOnClickListener {
            val cidr = txtSubred.text.toString().trim()
            networkManager.logToConsole("DescubrimientoCamaras", "Iniciando escaneo LAN en: $cidr")
            ejecutarEscaneoDeRedCompleto(cidr)
        }

        val targetCamera = intent.getStringExtra("TARGET_CAMERA") ?: "INGRESO"
        gridView.setOnItemClickListener { _, _, position, _ ->
            val urlSeleccionada = listaUrlsEncontradas[position]
            val jsonConfig = parseRtspUrlToJson(urlSeleccionada)
            if (targetCamera == "SALIDA") {
                mySettings.saveString("URL_CAMARA_PLACAS_SALIDA", jsonConfig)
            } else {
                mySettings.saveString("URL_CAMARA_PLACAS_INGRESO", jsonConfig)
            }
            mySettings.saveString("URL_CAMARA_PLACAS_PREFERIDA", urlSeleccionada)
            networkManager.logToConsole("DescubrimientoCamaras", "✅ Cámara de Placas ($targetCamera) configurada: $urlSeleccionada")
            Toast.makeText(this, "Cámara de Placas ($targetCamera) configurada correctamente.", Toast.LENGTH_LONG).show()
            finish()
        }

        miIp = (application as RondyApplication).networkManager.getMiIp()
        val prefix = miIp.substringBeforeLast(".") + ".0/24"
        txtSubred.setText(prefix)
    }

    private fun observeLogs() {
        lifecycleScope.launch {
            networkManager.consoleLogs.collectLatest { logs ->
                val txtConsole = findViewById<TextView>(R.id.txtConsole)
                val scrollConsole = findViewById<ScrollView>(R.id.scrollConsole)
                txtConsole?.text = logs.joinToString("\n")
                scrollConsole?.post {
                    scrollConsole.fullScroll(View.FOCUS_DOWN)
                }
            }
        }
    }

    private fun parseRtspUrlToJson(rtspUrl: String): String {
        try {
            val cleanUrl = rtspUrl.substringAfter("@")
            val ip = cleanUrl.substringBefore(":")
            val portAndStream = cleanUrl.substringAfter(":")
            val port = portAndStream.substringBefore("/")
            val stream = portAndStream.substringAfter("/")
            return "{\"ip\":\"$ip\",\"port\":\"$port\",\"stream\":\"$stream\"}"
        } catch (e: Exception) {
            return "{\"ip\":\"\",\"port\":\"554\",\"stream\":\"stream\"}"
        }
    }

    private fun cargarCamarasDesdeCacheExistente() {
        val cacheList = mySettings.getSimpleList("CACHE_CAMARAS_LAN_LOCALIZADAS")
        if (cacheList.isNotEmpty()) {
            listaUrlsEncontradas.addAll(cacheList)
            lifecycleScope.launch(Dispatchers.Default) {
                cacheList.forEach { url ->
                    // Genera un bitmap de previsualización estático a partir de la URL guardada
                    val previewFrame = extraerFrameEstaticoDeRtsp(url)
                    withContext(Dispatchers.Main) {
                        listaCamarasAdapterData.add(Pair(url, previewFrame))
                        adapter.notifyDataSetChanged()
                    }
                }
            }
        }
    }

    private fun ejecutarEscaneoDeRedCompleto(segmentoCidr: String) {
        val progressEscaneo = findViewById<ProgressBar>(R.id.progressEscaneo)
        val txtDetalle = findViewById<TextView>(R.id.txtProgresoDetalle)

        txtDetalle.text = "Iniciando escaneo..."
        btnEscanear.isEnabled = false
        progressEscaneo.visibility = View.VISIBLE
        txtDetalle.visibility = View.VISIBLE
        progressEscaneo.progress = 0
        val ipsProcesadas = java.util.concurrent.atomic.AtomicInteger(0)

        listaUrlsEncontradas.clear()
        listaCamarasAdapterData.clear()
        adapter.notifyDataSetChanged()

        networkManager.logToConsole("DescubrimientoCamaras", "🚀 Iniciando escaneo de red en segmento: $segmentoCidr")

        lifecycleScope.launch(Dispatchers.IO) {
            val baseIp = segmentoCidr.substringBeforeLast(".") + "."
            val rstp_user= mySettings.getString("RSTP_USER", "admin")
            val rstp_pass= mySettings.getString("RSTP_PASS", "admin123")
            //val passwordCamara = "${rstp_user}:${rstp_pass}"
            val semaforo = kotlinx.coroutines.sync.Semaphore(15)

            val deferreds = (1..254).map { host ->
                async {
                    semaforo.withPermit {
                        val ipAProbar = "$baseIp$host"
                        if (ipAProbar == miIp) return@async
                        withContext(Dispatchers.Main) {
                            txtDetalle.text = "Probando: $ipAProbar"
                        }
                        if (verificarPuertoAbierto(ipAProbar, 554, timeoutMs = 800)) {
                            networkManager.logToConsole("DescubrimientoCamaras", "🔓 Puerto 554 abierto en IP: $ipAProbar. Validando RTSP...")
                            for (sufijo in sufijosStreamsProbar) {
                                //val urlCompletaRtsp = "rtsp://$passwordCamara@$ipAProbar:554/$sufijo"
                                val urlCompletaRtsp = Uri.Builder()
                                    .scheme("rtsp")
                                    .encodedAuthority("${Uri.encode(rstp_user)}:${Uri.encode(rstp_pass)}@${ipAProbar}:554")
                                    .appendPath(sufijo)
                                    .build()
                                val bitmapCapturado = validarYCapturarFrameRtsp(urlCompletaRtsp.toString())

                                if (bitmapCapturado != null) {
                                    networkManager.logToConsole("DescubrimientoCamaras", "✅ ¡Cámara ANPR encontrada!: $urlCompletaRtsp")
                                    withContext(Dispatchers.Main) {
                                        listaUrlsEncontradas.add(urlCompletaRtsp.toString())
                                        listaCamarasAdapterData.add(Pair(urlCompletaRtsp.toString(), bitmapCapturado))
                                        adapter.notifyDataSetChanged()
                                    }
                                    break
                                }else{
                                    networkManager.logToConsole("DescubrimientoCamaras", "  --->>> ❌ No se pudo obtenre imagen de la cámara: $urlCompletaRtsp")
                                }
                            }
                        }

                        val actual = ipsProcesadas.incrementAndGet()
                        withContext(Dispatchers.Main) {
                            progressEscaneo.progress = actual
                            if (actual >= 254) {
                                txtDetalle.text = "Escaneo completado"
                            }
                        }
                    }
                }
            }

            deferreds.awaitAll()

            mySettings.saveSingleList("CACHE_CAMARAS_LAN_LOCALIZADAS", listaUrlsEncontradas)
            networkManager.logToConsole("DescubrimientoCamaras", "🏁 Escaneo finalizado. Se encontraron ${listaUrlsEncontradas.size} cámaras.")

            withContext(Dispatchers.Main) {
                btnEscanear.isEnabled = true
                progressBar.visibility = View.GONE
                Toast.makeText(applicationContext, "Escaneo finalizado. Se encontraron ${listaUrlsEncontradas.size} cámaras.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun verificarPuertoAbierto(ip: String, puerto: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { socket ->
                Log.d("Escaneo", "Probando $ip:$puerto...")
                socket.connect(InetSocketAddress(ip, puerto), timeoutMs)
                Log.d("Escaneo", "¡ÉXITO en $ip!")
                true
            }
        } catch (e: Exception) {
            // Esto te dirá si es "Timeout", "Host unreachable" o "Permission denied"
            Log.e("Escaneo", "Fallo en $ip: ${e.message}")
            false
        }
    }

    private suspend fun validarYCapturarFrameRtsp(urlRtsp: String): Bitmap? = withContext(Dispatchers.IO) {
        var snapshotBitmap: Bitmap? = null
        var streamConectado = false
        val vlcArgs = ArrayList<String>().apply {
            add("--rtsp-tcp")
            add("--network-caching=500")
            add("--no-audio")
            add("--no-stats")
            add("--swscale-mode=0")
        }

        var vlcCore: LibVLC? = null
        var player: MediaPlayer? = null
        var mediaObj: Media? = null

        try {
            vlcCore = LibVLC(this@DescubrimientoCamarasActivity, vlcArgs)
            player = MediaPlayer(vlcCore)

            withContext(Dispatchers.Main) {
                val dummyLayout = findViewById<org.videolan.libvlc.util.VLCVideoLayout>(R.id.vlcDummySurface)
                if (dummyLayout != null) {
                    player.attachViews(dummyLayout, null, true, false)
                }
            }

            mediaObj = Media(vlcCore, android.net.Uri.parse(urlRtsp)).apply {
                setHWDecoderEnabled(false, false) // Usar software decoding para máxima compatibilidad RTSP
            }
            mediaObj.addOption(":clock-jitter=0")
            mediaObj.addOption(":clock-synchro=0")

            player.media = mediaObj
            player.play()

            val timeout = 8000L
            val startTime = System.currentTimeMillis()

            while (System.currentTimeMillis() - startTime < timeout) {
                if (player?.isPlaying == true) {
                    streamConectado = true
                    delay(800)

                    val snapshotFile = java.io.File(cacheDir, "snap_${System.currentTimeMillis()}.png")
                    val path = snapshotFile.absolutePath

                    val exito = try {
                        val method = player.javaClass.getMethod(
                            "takeSnapshot",
                            Int::class.javaPrimitiveType,
                            String::class.java,
                            Int::class.javaPrimitiveType,
                            Int::class.javaPrimitiveType
                        )
                        method.invoke(player, 0, path, 300, 200) as Boolean
                    } catch (e: Exception) {
                        false
                    }

                    if (exito) {
                        delay(400)
                        if (snapshotFile.exists() && snapshotFile.length() > 0) {
                            val options = BitmapFactory.Options().apply { inSampleSize = 2 }
                            snapshotBitmap = BitmapFactory.decodeFile(path, options)
                            snapshotFile.delete()
                            if (snapshotBitmap != null) break
                        }
                    } else {
                        // Si isPlaying es true pero takeSnapshot no está soportado en este binario
                        break
                    }
                }
                delay(300)
            }
        } catch (e: Exception) {
            Log.e("ScanCam", "Error validando $urlRtsp: ${e.message}")
        } finally {
            withContext(Dispatchers.Main) {
                try {
                    player?.detachViews()
                } catch (e: Exception) {}
            }
            player?.stop()
            mediaObj?.release()
            player?.release()
            vlcCore?.release()
        }

        if (streamConectado) {
            return@withContext snapshotBitmap ?: extraerFrameEstaticoDeRtsp(urlRtsp)
        }
        return@withContext null
    }

    private fun extraerFrameEstaticoDeRtsp(urlRtsp: String): Bitmap {
        // Genera un bitmap de contingencia genérico por si la cámara no permite clonar sus pixeles en frío
        val bitmapFallback = Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmapFallback)
        canvas.drawColor(Color.parseColor("#333333"))
        val paint = Paint().apply {
            color = Color.GREEN
            textSize = 24f
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("CAM ACTIVA", 150f, 100f, paint)
        return bitmapFallback
    }

    // --- Base GridAdapter Interno para Renderizar las Tarjetas Estáticas ---
    private inner class CamarasGridAdapter : BaseAdapter() {
        override fun getCount(): Int = listaCamarasAdapterData.size
        override fun getItem(position: Int): Any = listaCamarasAdapterData[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val item = listaCamarasAdapterData[position]
            val layout = LayoutInflater.from(this@DescubrimientoCamarasActivity).inflate(android.R.layout.activity_list_item, null)

            val icon = layout.findViewById<ImageView>(android.R.id.icon)
            val text = layout.findViewById<TextView>(android.R.id.text1)

            text.text = item.first.substringAfterLast("@") // Muestra la IP limpia sin credenciales
            text.setTextColor(Color.WHITE)
            icon.setImageBitmap(item.second) // Asigna el frame estático

            return layout
        }
    }
}