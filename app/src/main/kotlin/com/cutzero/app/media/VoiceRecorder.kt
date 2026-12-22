package com.cutzero.app.media

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import java.io.File

/** Records the microphone to an AAC file. Start and stop block briefly, so call them off the main thread. */
class VoiceRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var file: File? = null

    @Synchronized
    fun start(output: File) {
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(48_000)
            r.setAudioEncodingBitRate(160_000)
            r.setOutputFile(output.path)
            r.prepare()
            r.start()
            recorder = r
            file = output
        } catch (e: Exception) {
            r.release()
            output.delete()
            throw e
        }
    }

    /** Returns the finished recording, or null when it was too short to hold any sound. */
    @Synchronized
    fun stop(): File? {
        val r = recorder ?: return null
        val out = file
        recorder = null
        file = null
        return try {
            r.stop()
            out
        } catch (e: RuntimeException) {
            Log.w("CutZero", "Recording was empty", e)
            out?.delete()
            null
        } finally {
            r.release()
        }
    }
}

/** With headphones on, the project can play during a voiceover without the microphone hearing it. */
fun hasHeadphones(context: Context): Boolean =
    context.getSystemService(AudioManager::class.java)
        .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .any {
            when (it.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET -> true
                else -> false
            }
        }
