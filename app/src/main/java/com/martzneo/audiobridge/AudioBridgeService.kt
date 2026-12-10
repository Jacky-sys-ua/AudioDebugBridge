package com.martzneo.audiobridge

import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import java.net.ServerSocket
import kotlin.concurrent.thread

class AudioBridgeService : Service() {

    @Volatile
    private var isRunning = false
    private var mediaProjection: MediaProjection? = null
    private var serverSocket: ServerSocket? = null

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP_BRIDGE") {
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: return START_NOT_STICKY
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra("DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra("DATA")
        } ?: return START_NOT_STICKY

        val mixPhoneMic = intent.getBooleanExtra("MIX_MIC", false)

        startForegroundNotification()
        val projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = projectionManager.getMediaProjection(resultCode, data)

        isRunning = true
        thread(name = "MartzPCMBridge") {
            val sampleRate = 48000
            val channelMask = AudioFormat.CHANNEL_IN_STEREO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, encoding) * 2

            val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .build()

            val gameRecorder = AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setAudioPlaybackCaptureConfig(playbackConfig)
                .build()

            // Uses MediaRecorder.AudioSource.DEFAULT (0) per RootEncoder/Glip findings
            // to prevent jitter and volume drops when VOICE_COMMUNICATION is active.
            val micRecorder = if (mixPhoneMic) {
                AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.DEFAULT)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(encoding)
                            .setSampleRate(sampleRate)
                            .setChannelMask(channelMask)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .build()
            } else null

            try {
                serverSocket = ServerSocket(28200)
                while (isRunning) {
                    val client = serverSocket?.accept() ?: break
                    val out = client.getOutputStream()

                    gameRecorder.startRecording()
                    micRecorder?.startRecording()

                    val gameBuf = ByteArray(2048)
                    val micBuf = ByteArray(2048)
                    val mixedBuf = ByteArray(2048)

                    try {
                        while (isRunning && !client.isClosed) {
                            val bytesRead = gameRecorder.read(gameBuf, 0, gameBuf.size)
                            if (bytesRead > 0) {
                                if (micRecorder != null) {
                                    micRecorder.read(micBuf, 0, bytesRead)
                                    var i = 0
                                    while (i < bytesRead - 1) {
                                        val gSample = ((gameBuf[i + 1].toInt() shl 8) or (gameBuf[i].toInt() and 0xFF)).toShort()
                                        val mSample = ((micBuf[i + 1].toInt() shl 8) or (micBuf[i].toInt() and 0xFF)).toShort()
                                        val mixed = (gSample.toInt() + mSample.toInt()).coerceIn(-32768, 32767)
                                        mixedBuf[i] = (mixed and 0xFF).toByte()
                                        mixedBuf[i + 1] = ((mixed shr 8) and 0xFF).toByte()
                                        i += 2
                                    }
                                    out.write(mixedBuf, 0, bytesRead)
                                } else {
                                    out.write(gameBuf, 0, bytesRead)
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // PC client disconnected; wait for next reconnect
                    } finally {
                        try { gameRecorder.stop() } catch (_: Exception) {}
                        try { micRecorder?.stop() } catch (_: Exception) {}
                        try { client.close() } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
            } finally {
                gameRecorder.release()
                micRecorder?.release()
            }
        }

        return START_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "martzneo_audio_bridge"
        val channel = NotificationChannel(channelId, "MartzNEO Audio Bridge", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        val stopIntent = Intent(this, AudioBridgeService::class.java).apply { action = "STOP_BRIDGE" }
        val stopPending = PendingIntent.getService(this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE)

        val notification = Notification.Builder(this, channelId)
            .setContentTitle("MartzNEO Audio Bridge Running")
            .setContentText("Streaming internal + voice audio on port 28200")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .addAction(Notification.Action.Builder(null, "Stop", stopPending).build())
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                101,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(101, notification)
        }
    }

    override fun onDestroy() {
        isRunning = false
        try { serverSocket?.close() } catch (_: Exception) {}
        mediaProjection?.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
