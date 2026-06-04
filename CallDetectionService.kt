package com.example.voicecallidplus

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.provider.CallLog
import android.provider.ContactsContract
import android.speech.tts.TextToSpeech
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.compose.ui.platform.ComposeView
import androidx.core.app.NotificationCompat
import com.example.voicecallidplus.ui.theme.VoiceCallIDPlusTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.util.Locale

class CallDetectionService : Service(), TextToSpeech.OnInitListener {

    private lateinit var telecomManager: TelecomManager
    private lateinit var windowManager: WindowManager
    private var overlayView: ComposeView? = null
    private lateinit var blacklistDataStore: BlacklistDataStore
    private var blacklistedNumbers = setOf<String>()
    private var shouldBlockUnknown = false
    private var textToSpeech: TextToSpeech? = null
    private var isTextToSpeechReady = false
    private var callReceiver: BroadcastReceiver? = null
    private var callLogObserver: ContentObserver? = null
    private var lastCallNumber: String? = null
    private var lastCallTime: Long = 0

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    companion object {
        const val NOTIFICATION_ID = 1
        const val CHANNEL_ID = "CallDetectionChannel"
        private val _isRunning = MutableStateFlow(false)
        val isRunning = _isRunning.asStateFlow()
    }

    @SuppressLint("MissingPermission")
    override fun onCreate() {
        super.onCreate()
        _isRunning.value = true
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        telecomManager = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        blacklistDataStore = BlacklistDataStore(this)

        textToSpeech = TextToSpeech(this, this)

        // Registrar receiver para Android < 14
        registerCallReceiver()
        
        // Registrar observer de CallLog para Android 14+
        registerCallLogObserver()

        serviceScope.launch {
            blacklistDataStore.getBlacklist.collect {
                blacklistedNumbers = it
                Log.d("CallDetectionService", "Lista negra cargada: $it")
            }
        }

        serviceScope.launch {
            blacklistDataStore.blockUnknownNumbers.collect {
                shouldBlockUnknown = it
                Log.d("CallDetectionService", "Bloqueo de desconocidos: $it")
            }
        }

        createNotificationChannel()
    }

    private fun registerCallLogObserver() {
        callLogObserver = object : ContentObserver(Handler()) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                Log.d("CallDetectionService", "=== CALLLOG OBSERVER ACTIVADO ===")
                checkNewCall()
            }
        }
        
        contentResolver.registerContentObserver(
            CallLog.Calls.CONTENT_URI,
            true,
            callLogObserver!!
        )
        Log.d("CallDetectionService", "CallLog Observer registrado")
    }

    @SuppressLint("Range", "MissingPermission")
    private fun checkNewCall() {
        try {
            val cursor = contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.DATE,
                    CallLog.Calls.NEW
                ),
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )

            cursor?.use {
                if (it.moveToFirst()) {
                    val number = it.getString(it.getColumnIndex(CallLog.Calls.NUMBER))
                    val type = it.getInt(it.getColumnIndex(CallLog.Calls.TYPE))
                    val date = it.getLong(it.getColumnIndex(CallLog.Calls.DATE))
                    val isNew = it.getInt(it.getColumnIndex(CallLog.Calls.NEW))

                    Log.d("CallDetectionService", "CallLog: number=$number, type=$type, date=$date, new=$isNew")

                    // Tipo 1 = ENTRANTE, solo procesar si es nueva llamada
                    if (type == CallLog.Calls.INCOMING_TYPE && isNew == 1) {
                        // Evitar duplicados
                        if (number != lastCallNumber || date > lastCallTime) {
                            lastCallNumber = number
                            lastCallTime = date
                            Log.d("CallDetectionService", ">>> NUEVA LLAMADA ENTRANTE DETECTADA: $number")
                            handleIncomingCall(number ?: "UNKNOWN")
                        } else {
                            Log.d("CallDetectionService", "Llamada ya procesada, ignorando")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("CallDetectionService", "Error al leer CallLog: ${e.message}")
        }
    }

    private fun registerCallReceiver() {
        callReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == TelephonyManager.ACTION_PHONE_STATE_CHANGED) {
                    val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
                    val phoneNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)

                    Log.d("CallDetectionService", "=== RECEIVER DISPARADO ===")
                    Log.d("CallDetectionService", "Estado: $state")
                    Log.d("CallDetectionService", "Número: $phoneNumber")

                    when (state) {
                        TelephonyManager.EXTRA_STATE_RINGING -> {
                            Log.d("CallDetectionService", ">>> LLAMADA ENTRANTE DETECTADA: $phoneNumber")
                            if (context != null) {
                                val callIntent = Intent(context, CallDetectionService::class.java)
                                callIntent.action = "INCOMING_CALL"
                                callIntent.putExtra("phone_number", phoneNumber)
                                try {
                                    context.startService(callIntent)
                                    Log.d("CallDetectionService", "Servicio iniciado correctamente")
                                } catch (e: Exception) {
                                    Log.e("CallDetectionService", "Error al iniciar servicio: ${e.message}")
                                }
                            }
                        }
                        TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                            Log.d("CallDetectionService", "Llamada contestada (OFFHOOK)")
                        }
                        TelephonyManager.EXTRA_STATE_IDLE -> {
                            Log.d("CallDetectionService", "Llamada finalizada (IDLE)")
                            if (context != null) {
                                val callIntent = Intent(context, CallDetectionService::class.java)
                                callIntent.action = "CALL_ENDED"
                                context.startService(callIntent)
                            }
                        }
                    }
                } else {
                    Log.d("CallDetectionService", "Receiver: acción desconocida = ${intent?.action}")
                }
            }
        }

        val intentFilter = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(callReceiver, intentFilter, Context.RECEIVER_EXPORTED)
                Log.d("CallDetectionService", "Receiver registrado con RECEIVER_EXPORTED (Android 13+)")
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                registerReceiver(callReceiver, intentFilter, Context.RECEIVER_NOT_EXPORTED)
                Log.d("CallDetectionService", "Receiver registrado con RECEIVER_NOT_EXPORTED (Android 8-12)")
            } else {
                registerReceiver(callReceiver, intentFilter)
                Log.d("CallDetectionService", "Receiver registrado (Android < 8)")
            }
        } catch (e: Exception) {
            Log.e("CallDetectionService", "Error al registrar receiver: ${e.message}")
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val result = textToSpeech?.setLanguage(Locale("es", "ES"))
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                Log.e("CallDetectionService", "Idioma no soportado, usando idioma por defecto")
                textToSpeech?.language = Locale.getDefault()
            }
            isTextToSpeechReady = true
            Log.i("CallDetectionService", "TextToSpeech inicializado correctamente")
            
            // Precargar TTS con un mensaje vacío para asegurar que esté listo
            textToSpeech?.speak("", TextToSpeech.QUEUE_FLUSH, null, "TTS_Warmup")
        } else {
            Log.e("CallDetectionService", "Error al inicializar TextToSpeech")
        }
    }

    @SuppressLint("Range")
    private fun getContactName(phoneNumber: String): String? {
        if (phoneNumber.isNullOrBlank()) return null
        
        try {
            // Primero intentar desde CallLog (más probable que funcione en Vivo)
            val callLogName = getNameFromCallLog(phoneNumber)
            if (callLogName != null) {
                Log.d("CallDetectionService", "Nombre desde CallLog: $callLogName")
                return callLogName
            }
            
            // Si no funciona, intentar desde contactos
            var normalizedNumber = phoneNumber.replace(Regex("[^0-9]"), "")
            if (normalizedNumber.length < 3) return null
            
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(normalizedNumber))
            val projection = arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME)
            val cursor = contentResolver.query(uri, projection, null, null, null)
            var contactName: String? = null
            if (cursor?.moveToFirst() == true) {
                val nameIndex = cursor.getColumnIndex(ContactsContract.PhoneLookup.DISPLAY_NAME)
                if (nameIndex >= 0) {
                    contactName = cursor.getString(nameIndex)
                }
            }
            cursor?.close()
            return contactName
        } catch (e: SecurityException) {
            Log.e("CallDetectionService", "Sin permiso para leer contactos: ${e.message}")
            return null
        } catch (e: Exception) {
            Log.e("CallDetectionService", "Error al buscar contacto: ${e.message}")
            return null
        }
    }

    @SuppressLint("Range", "MissingPermission")
    private fun getNameFromCallLog(phoneNumber: String): String? {
        try {
            var normalizedNumber = phoneNumber.replace(Regex("[^0-9]"), "")
            
            val cursor = contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE),
                "${CallLog.Calls.NUMBER} LIKE ?",
                arrayOf("%$normalizedNumber"),
                "${CallLog.Calls.DATE} DESC"
            )
            
            cursor?.use {
                if (it.moveToFirst()) {
                    val cachedName = it.getString(it.getColumnIndex(CallLog.Calls.CACHED_NAME))
                    Log.d("CallDetectionService", "CallLog CACHED_NAME: $cachedName")
                    if (!cachedName.isNullOrBlank()) {
                        return cachedName
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("CallDetectionService", "Error al obtener nombre del CallLog: ${e.message}")
        }
        return null
    }

    private fun blockNumber(number: String) {
        serviceScope.launch {
            blacklistDataStore.addToBlacklist(number)
            Log.d("CallDetectionService", "Número $number añadido a la lista negra.")
        }
    }


    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = createNotification()
        startForeground(NOTIFICATION_ID, notification)

        intent?.let {
            when (it.action) {
                "INCOMING_CALL" -> {
                    val phoneNumber = it.getStringExtra("phone_number")
                    if (!phoneNumber.isNullOrEmpty()) {
                        handleIncomingCall(phoneNumber)
                    } else {
                        handleIncomingCall("") // Manejar como desconocido
                    }
                }
                "CALL_ENDED" -> {
                    hideOverlay()
                }
                "TEST_TTS" -> {
                    Log.d("CallDetectionService", "=== PRUEBA DE TTS SOLICITADA ===")
                    testTextToSpeech()
                }
            }
        }

        return START_STICKY
    }

    private fun testTextToSpeech() {
        Log.d("CallDetectionService", "Iniciando prueba de TTS...")
        val testMessage = "Prueba de voz. Llamada entrante de número de prueba"
        
        serviceScope.launch {
            var attempts = 0
            while (!isTextToSpeechReady && attempts < 30) {
                delay(100)
                attempts++
            }

            if (isTextToSpeechReady && textToSpeech != null) {
                Log.i("CallDetectionService", "TTS listo. Anunciando: '$testMessage'")
                val result = textToSpeech?.speak(testMessage, TextToSpeech.QUEUE_FLUSH, null, "TestAnnouncement")
                Log.i("CallDetectionService", "Resultado de speak(): $result")
            } else {
                Log.e("CallDetectionService", "TTS no está listo después de $attempts intentos")
            }
        }
    }

    @SuppressLint("MissingPermission", "Range")
    private fun handleIncomingCall(phoneNumber: String) {
        Log.d("CallDetectionService", "=== handleIncomingCall: $phoneNumber ===")
        
        var finalNumber = phoneNumber
        
        // Si el número está vacío, intentar obtenerlo del CallLog (para fabricantes como Vivo)
        if (phoneNumber.isNullOrBlank()) {
            Log.d("CallDetectionService", "Número vacío, intentando obtener del CallLog...")
            finalNumber = getLatestIncomingCallNumber() ?: ""
            Log.d("CallDetectionService", "Número obtenido del CallLog: $finalNumber")
        }
        
        // Verificar si es número desconocido/oculto y debe ser bloqueado
        val isUnknown = finalNumber.isNullOrEmpty() || finalNumber == "UNKNOWN" || finalNumber == "PRIVATE"

        if (isUnknown && shouldBlockUnknown) {
            Log.d("CallDetectionService", "Bloqueando llamada desconocida/privada")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                telecomManager.endCall()
            }
            hideOverlay()
            return
        }

        // Verificar lista negra
        if (!isUnknown && blacklistedNumbers.contains(finalNumber)) {
            Log.d("CallDetectionService", "Bloqueando llamada de número en lista negra: $finalNumber")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                telecomManager.endCall()
            }
            hideOverlay()
            return
        }

        val contactName = getContactName(finalNumber)
        val displayName = if (isUnknown) "Número desconocido" else (contactName ?: finalNumber)

        Log.d("CallDetectionService", "Llamada entrante de: $displayName (contactName=$contactName)")
        try {
            showOverlay(contactName, if (isUnknown) "Desconocido" else finalNumber)
        } catch (e: Exception) {
            Log.e("CallDetectionService", "Error mostrando overlay: ${e.message}")
        }
        announceCall(contactName, finalNumber, isUnknown)
    }

    @SuppressLint("Range", "MissingPermission")
    private fun getLatestIncomingCallNumber(): String? {
        try {
            val cursor = contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE),
                "${CallLog.Calls.TYPE} = ?",
                arrayOf(CallLog.Calls.INCOMING_TYPE.toString()),
                "${CallLog.Calls.DATE} DESC"
            )
            cursor?.use {
                if (it.moveToFirst()) {
                    val number = it.getString(it.getColumnIndex(CallLog.Calls.NUMBER))
                    Log.d("CallDetectionService", "getLatestIncomingCallNumber: $number")
                    return number
                }
            }
        } catch (e: Exception) {
            Log.e("CallDetectionService", "Error al obtener número del CallLog: ${e.message}")
        }
        return null
    }

    override fun onDestroy() {
        super.onDestroy()
        _isRunning.value = false
        serviceScope.cancel()
        hideOverlay()
        
        // Cancelar registro del receiver
        try {
            callReceiver?.let {
                unregisterReceiver(it)
                Log.d("CallDetectionService", "Receiver dinámico cancelado")
            }
        } catch (e: Exception) {
            Log.e("CallDetectionService", "Error al cancelar receiver: ${e.message}")
        }
        
        // Cancelar registro del observer
        callLogObserver?.let {
            contentResolver.unregisterContentObserver(it)
            Log.d("CallDetectionService", "CallLog Observer cancelado")
        }
        
        textToSpeech?.stop()
        textToSpeech?.shutdown()
    }

    private fun announceCall(contactName: String?, phoneNumber: String, isUnknown: Boolean = false) {
        val displayName = when {
            isUnknown -> "Número desconocido"
            contactName != null -> contactName
            else -> phoneNumber
        }
        val announcement = "Llamada de $displayName"

        Log.d("CallDetectionService", "Solicitud para anunciar: '$announcement' (TTS ready: $isTextToSpeechReady)")

        serviceScope.launch {
            // Esperar a que el TTS esté listo (máximo 2 segundos)
            var attempts = 0
            while (!isTextToSpeechReady && attempts < 20) {
                delay(100)
                attempts++
            }

            if (isTextToSpeechReady && textToSpeech != null) {
                // Establecer parámetros óptimos para anuncio de llamadas
                textToSpeech?.setPitch(1.0f)  // Tono normal
                textToSpeech?.setSpeechRate(0.9f)  // Ligeramente más lento para claridad
                
                Log.i("CallDetectionService", "TTS listo. Anunciando: '$announcement'")
                val result = textToSpeech?.speak(announcement, TextToSpeech.QUEUE_FLUSH, null, "CallAnnouncement")
                Log.i("CallDetectionService", "Resultado de speak(): $result")
            } else {
                Log.e("CallDetectionService", "No se pudo anunciar. TTS no se inicializó a tiempo.")
            }
        }
    }

    private fun showOverlay(contactName: String?, phoneNumber: String) {
        hideOverlay()

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 100
        }

        overlayView = ComposeView(this).apply {
            setContent {
                VoiceCallIDPlusTheme {
                    CallOverlay(
                        contactName = contactName,
                        phoneNumber = phoneNumber,
                        onBlock = {
                            blockNumber(phoneNumber)
                            hideOverlay()
                        }
                    )
                }
            }
        }
        windowManager.addView(overlayView, params)
    }

    private fun hideOverlay() {
        overlayView?.let {
            windowManager.removeView(it)
            overlayView = null
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(CHANNEL_ID, "Canal del Servicio de Detección de Llamadas", NotificationManager.IMPORTANCE_DEFAULT)
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(serviceChannel)
        }
    }

    private fun createNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("VoiceCall ID+")
            .setContentText("Servicio de detección de llamadas activo")
            .setSmallIcon(R.mipmap.ic_launcher)
            .build()
    }

    override fun onBind(intent: Intent): IBinder? {
        return null
    }
}