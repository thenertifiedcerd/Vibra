package com.audiohaptics.demo

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import kotlin.math.max

class PlaybackCaptureService : Service() {
    inner class LocalBinder : Binder() {
        val service: PlaybackCaptureService
            get() = this@PlaybackCaptureService
    }

    private val binder = LocalBinder()
    @Volatile private var recording = false
    @Volatile private var inForeground = false
    private var projection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    private var samplesCallback: ((ShortArray, Int) -> Unit)? = null
    private var errorCallback: ((Throwable) -> Unit)? = null
    private var projectionCallback: MediaProjection.Callback? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Playback capture",
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()
        return START_NOT_STICKY
    }

    private fun ensureForeground() {
        if (inForeground) return
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Audio Haptics is capturing audio")
            .setContentText("Playback capture is active")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        inForeground = true
    }

    override fun onBind(intent: Intent?): IBinder = binder

    @Synchronized
    fun startCapture(
        resultCode: Int,
        resultData: Intent,
        onSamples: (ShortArray, Int) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "Playback capture requires Android 10 or newer"
        }
        stopCapture()
        ensureForeground()
        samplesCallback = onSamples
        errorCallback = onError
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val activeProjection = manager.getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("System did not grant playback capture")
            projection = activeProjection
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    val callback = errorCallback
                    stopCapture()
                    callback?.invoke(IllegalStateException("System stopped playback capture"))
                }
            }
            projectionCallback = callback
            activeProjection.registerCallback(callback, Handler(Looper.getMainLooper()))

            val sampleRateHz = SAMPLE_RATE_HZ
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRateHz)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(activeProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val minBufferBytes = AudioRecord.getMinBufferSize(
                sampleRateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            check(minBufferBytes > 0) {
                "AudioRecord rejected the playback-capture format ($minBufferBytes)"
            }
            val bufferBytes = max(minBufferBytes, MIN_BUFFER_BYTES)
            val recorder = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
            audioRecord = recorder
            check(recorder.state == AudioRecord.STATE_INITIALIZED) {
                "AudioRecord could not initialize playback capture"
            }
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                "AudioRecord did not enter the recording state"
            }

            recording = true
            val chunk = ShortArray(PCM_CHUNK_SAMPLES)
            captureThread = Thread({
                try {
                    while (recording) {
                        val count = recorder.read(chunk, 0, chunk.size, AudioRecord.READ_BLOCKING)
                        if (count > 0 && recording) {
                            samplesCallback?.invoke(chunk, count)
                        } else if (count < 0 && recording) {
                            errorCallback?.invoke(
                                IllegalStateException("AudioRecord playback capture failed ($count)")
                            )
                            break
                        }
                    }
                } catch (t: Exception) {
                    if (recording) errorCallback?.invoke(t)
                }
            }, "AudioHaptics-PlaybackCapture").apply {
                isDaemon = true
                start()
            }
        } catch (t: Exception) {
            stopCapture()
            throw t
        }
    }

    @Synchronized
    fun stopCapture() {
        recording = false
        val thread = captureThread
        captureThread = null
        val recorder = audioRecord
        audioRecord = null
        if (recorder != null) {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            } catch (t: IllegalStateException) {
                Log.w(TAG, "AudioRecord was already stopped", t)
            }
        }
        thread?.interrupt()
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        recorder?.release()
        projectionCallback?.let { callback ->
            projection?.unregisterCallback(callback)
        }
        projectionCallback = null
        projection?.stop()
        projection = null
        samplesCallback = null
        errorCallback = null
    }

    override fun onDestroy() {
        stopCapture()
        inForeground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val SAMPLE_RATE_HZ = 44_100
        private const val CHANNEL_ID = "playback_capture"
        private const val NOTIFICATION_ID = 47
        private const val MIN_BUFFER_BYTES = 4096
        private const val PCM_CHUNK_SAMPLES = 512
        private const val TAG = "PlaybackCaptureService"
    }
}
