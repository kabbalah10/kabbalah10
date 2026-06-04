package com.example.voicecallidplus

import android.content.Intent
import android.net.Uri
import android.telecom.Call
import android.telecom.CallScreeningService
import android.util.Log

class CallScreeningServiceImpl : CallScreeningService() {
    override fun onScreenCall(callDetails: Call.Details) {
        try {
            val handle: Uri? = callDetails.handle
            val number = handle?.schemeSpecificPart ?: ""
            Log.d("CallScreeningService", "onScreenCall: number=$number")

            // Start existing CallDetectionService to reuse TTS logic
            val intent = Intent(this, CallDetectionService::class.java).apply {
                action = "INCOMING_CALL"
                putExtra("phone_number", number)
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }

            // Allow the call to proceed (do not block). Build a neutral response.
            val response = CallScreeningService.CallResponse.Builder()
                .setDisallowCall(false)
                .setSilenceCall(false)
                .setRejectCall(false)
                .build()
            respondToCall(callDetails, response)
        } catch (e: Exception) {
            Log.e("CallScreeningService", "Error in onScreenCall: ${'$'}{e.message}")
        }
    }
}
