package com.jarvis.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Route le micro vers l'écouteur Bluetooth (liaison SCO) pendant l'écoute.
 * connect() peut attendre jusqu'à 2,5 s : à appeler hors du thread d'interface.
 * Sans écouteur Bluetooth branché, il ne fait rien et répond tout de suite.
 */
class BluetoothMic(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    @Volatile private var active = false
    private var previousMode = AudioManager.MODE_NORMAL

    private fun headsetPresent(): Boolean = try {
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }
    } catch (_: Exception) {
        true
    }

    @Suppress("DEPRECATION")
    fun connect(): Boolean {
        if (active) return true
        if (!audioManager.isBluetoothScoAvailableOffCall || !headsetPresent()) return false
        val latch = CountDownLatch(1)
        var connected = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (isInitialStickyBroadcast) return
                when (intent?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)) {
                    AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                        connected = true
                        latch.countDown()
                    }
                    AudioManager.SCO_AUDIO_STATE_ERROR -> latch.countDown()
                    else -> Unit
                }
            }
        }
        return try {
            appContext.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
            previousMode = audioManager.mode
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            audioManager.startBluetoothSco()
            active = true
            latch.await(2500, TimeUnit.MILLISECONDS)
            if (connected) {
                audioManager.isBluetoothScoOn = true
                true
            } else {
                release()
                false
            }
        } catch (_: Exception) {
            release()
            false
        } finally {
            try { appContext.unregisterReceiver(receiver) } catch (_: Exception) { }
        }
    }

    /** Rend le son normal (stéréo) pour que la réponse soit lue proprement dans l'écouteur. */
    @Suppress("DEPRECATION")
    fun release() {
        if (!active) return
        try {
            audioManager.isBluetoothScoOn = false
            audioManager.stopBluetoothSco()
            audioManager.mode = previousMode
        } catch (_: Exception) { }
        active = false
    }
}
