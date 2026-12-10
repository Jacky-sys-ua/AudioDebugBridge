package com.martzneo.audiobridge
import com.martzneo.audiobridge.R
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class AudioBridgeService : Service() {

    companion object {
        const val CHANNEL_ID = "MartzAudioBridgeChannel"
        const val NOTIFICATION_ID = 28200
        const val PORT = 28200

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val EXTRA_MIX_MIC = "mix_mic"
        const val ACTION_STOP = "com.martzneo.audiobridge.STOP"
    }

    @Volatile
    private var isRunning = false

    private var mediaProjection: MediaProjection? = null
    private var serverSocket: ServerSocket? = null
    private var clientSocket: Socket? = null
    private var gameAudioRecord: AudioRecord? = null
    private var micAudioRecord: AudioRecord? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopBridge()
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED

        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }

        val mixMic = intent?.getBooleanExtra(EXTRA_MIX_MIC, false) ?: false

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            Log.e("AudioBridgeService", "Missing valid MediaProjection resultCode or data")
            stopSelf()
            return START_NOT_STICKY
        }

        // Release any previous session before registering a new audio policy
        stopBridge()

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            Log.e("AudioBridgeService", "getMediaProjection returned null")
            stopSelf()
            return START_NOT_STICKY
        }

        mediaProjection = projection
        isRunning = true

        thread(name = "MartzPCMBridge", isDaemon = true) {
            runAudioBridgeLoop(projection, mixMic)
        }

        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun runAudioBridgeLoop(projection: MediaProjection, mixMic: Boolean) {
        val sampleRate = 48000
        val channelMask = AudioFormat.CHANNEL_IN_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT

        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, encoding)
        val bufferSize = if (minBuf > 0) minBuf * 2 else 8192

        val record: AudioRecord = try {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setAudioPlaybackCaptureConfig(config)
                .build()
        } catch (e: Exception) {
            Log.e("AudioBridgeService", "Failed to build AudioPlaybackCapture AudioRecord", e)
            stopBridge()
            stopSelf()
            return
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.e("AudioBridgeService", "Game AudioRecord failed to initialize")
            record.release()
            stopBridge()
            stopSelf()
            return
        }

        gameAudioRecord = record

        var optionalMic: AudioRecord? = null
        if (mixMic) {
            try {
                val mic = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRate,
                    channelMask,
                    encoding,
                    bufferSize
                )
                if (mic.state == AudioRecord.STATE_INITIALIZED) {
                    optionalMic = mic
                    micAudioRecord = mic
                } else {
                    mic.release()
                }
            } catch (e: Exception) {
                Log.w("AudioBridgeService", "Optional mic capture unavailable", e)
            }
        }

        try {
            record.startRecording()
            optionalMic?.startRecording()

            val server = ServerSocket(PORT).apply {
                reuseAddress = true
            }
            serverSocket = server
            Log.i("AudioBridgeService", "Listening on TCP port $PORT")

            while (isRunning) {
                val socket = try {
                    server.accept()
                } catch (e: Exception) {
                    if (isRunning) Log.e("AudioBridgeService", "Socket accept error", e)
                    break
                }

                clientSocket = socket
                socket.tcpNoDelay = true
                Log.i("AudioBridgeService", "PC receiver connected on port $PORT")

                streamPcmToClient(socket.getOutputStream(), record, optionalMic, bufferSize)

                try {
                    socket.close()
                } catch (_: Exception) {
                }
                clientSocket = null
            }
        } catch (e: Exception) {
            if (isRunning) {
                Log.e("AudioBridgeService", "Audio bridge loop error", e)
            }
        } finally {
            stopBridge()
        }
    }

    private fun streamPcmToClient(
        out: OutputStream,
        gameRecord: AudioRecord,
        micRecord: AudioRecord?,
        bufferSize: Int
    ) {
        val gameBuf = ByteArray(bufferSize)
        val micBuf = ByteArray(bufferSize)

        while (isRunning) {
            val readBytes = gameRecord.read(gameBuf, 0, gameBuf.size)
            if (readBytes <= 0) continue

            if (micRecord != null) {
                val micRead = micRecord.read(micBuf, 0, readBytes)
                if (micRead > 0) {
                    mixPcm16InPlace(gameBuf, micBuf, minOf(readBytes, micRead))
                }
            }

            try {
                out.write(gameBuf, 0, readBytes)
                out.flush()
            } catch (e: Exception) {
                Log.i("AudioBridgeService", "PC receiver disconnected: ${e.message}")
                break
            }
        }
    }

    private fun mixPcm16InPlace(primary: ByteArray, secondary: ByteArray, length: Int) {
        var i = 0
        while (i + 1 < length) {
            val s1 = ((primary[i + 1].toInt() shl 8) or (primary[i].toInt() and 0xFF)).toShort().toInt()
            val s2 = ((secondary[i + 1].toInt() shl 8) or (secondary[i].toInt() and 0xFF)).toShort().toInt()
            val mixed = (s1 + s2).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            primary[i] = (mixed and 0xFF).toByte()
            primary[i + 1] = ((mixed shr 8) and 0xFF).toByte()
            i += 2
        }
    }

    private fun stopBridge() {
        isRunning = false

        try {
            clientSocket?.close()
        } catch (_: Exception) {
        }
        clientSocket = null

        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null

        try {
            gameAudioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            gameAudioRecord?.release()
        } catch (_: Exception) {
        }
        gameAudioRecord = null

        try {
            micAudioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            micAudioRecord?.release()
        } catch (_: Exception) {
        }
        micAudioRecord = null

        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
    }

    override fun onDestroy() {
        stopBridge()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "MartzAudioBridge Stream",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MartzAudioBridge Active")
            .setContentText("Streaming internal & squad audio on port $PORT")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }
}
