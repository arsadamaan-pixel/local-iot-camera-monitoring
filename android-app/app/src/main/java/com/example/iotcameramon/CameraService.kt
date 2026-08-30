package com.example.iotcameramon

// This is for educational research in a controlled lab environment on self-owned devices only.
// Foreground service only: while it runs, the persistent "Camera Active" notification stays
// visible so the device owner always knows this service is active — whether it is idle,
// waiting for a Start command from the dashboard, or actively streaming.

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import android.util.Size
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.coroutines.resume

class CameraService : LifecycleService() {

    companion object {
        private const val CHANNEL_ID = "camera_monitor_channel"
        private const val NOTIFICATION_ID = 1

        // Live view frame rate: one frame every 200ms (~5 fps), light enough for local WiFi.
        private const val FRAME_INTERVAL_MS = 200L
        private const val LIVE_FRAME_JPEG_QUALITY = 50

        private const val AUDIO_SAMPLE_RATE_HZ = 16_000

        private const val PREFS_NAME = "iot_camera_prefs"
        private const val KEY_DEVICE_ID = "device_id"

        // Must match DISCOVERY_PORT in server/app.py.
        private const val DISCOVERY_PORT = 5052
        private const val DISCOVERY_LISTEN_TIMEOUT_MS = 4000
        private const val DISCOVERY_RETRY_INTERVAL_MS = 10_000L

        // How often the endpoint is checked for a Start/Stop command from the dashboard. There
        // are no buttons on the phone itself — this poll is the only thing driving whether the
        // camera/mic are actually in use.
        private const val COMMAND_POLL_INTERVAL_MS = 3_000L
    }

    private lateinit var deviceId: String
    private lateinit var networkClient: NetworkClient
    private lateinit var cameraExecutor: ExecutorService
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var cameraProvider: ProcessCameraProvider? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var audioJob: Job? = null
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var isStreaming = false

    @Volatile
    private var lastFrameSentAtMs = 0L

    override fun onCreate() {
        super.onCreate()
        // Stable per-install ID so the same phone always shows up as the same card on the
        // multi-device dashboard, instead of a new one appearing every time it reconnects.
        deviceId = getOrCreateDeviceId()
        networkClient = NetworkClient(this, deviceId)
        cameraExecutor = Executors.newSingleThreadExecutor()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification(streaming = false))

        serviceScope.launch { cameraProvider = getCameraProvider() }
        startDiscoveryLoop()
        startCommandPollLoop()
    }

    private fun getOrCreateDeviceId(): String {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.getString(KEY_DEVICE_ID, null)?.let { return it }

        val newId = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE_ID, newId).apply()
        return newId
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_STICKY
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Camera Monitoring",
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(streaming: Boolean): Notification {
        val text = if (streaming) {
            "Live video and audio monitoring is running on this device"
        } else {
            "Waiting for a Start command from the dashboard"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Camera Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(streaming: Boolean) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(streaming))
    }

    // --- Auto-discovery: finds the server's IP on the local WiFi network in the background,
    // with no button and no manual URL entry needed on the phone. Retried periodically so it
    // keeps working even if the laptop's server starts after the phone does, or its IP changes
    // later. See server/app.py's _broadcast_presence for the other end of this.
    private fun startDiscoveryLoop() {
        serviceScope.launch {
            while (isActive) {
                val found = discoverServerUrl()
                if (found != null) {
                    NetworkClient.saveServerUrl(this@CameraService, found)
                }
                delay(DISCOVERY_RETRY_INTERVAL_MS)
            }
        }
    }

    private fun discoverServerUrl(): String? {
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket(null).apply {
                reuseAddress = true
                soTimeout = DISCOVERY_LISTEN_TIMEOUT_MS
                bind(InetSocketAddress(DISCOVERY_PORT))
            }

            val buffer = ByteArray(512)
            val packet = DatagramPacket(buffer, buffer.size)
            socket.receive(packet)

            val message = String(packet.data, 0, packet.length)
            val json = JSONObject(message)
            val httpPort = json.optInt("http_port", -1)
            val senderIp = packet.address?.hostAddress

            if (httpPort > 0 && senderIp != null) "http://$senderIp:$httpPort" else null
        } catch (e: Exception) {
            null
        } finally {
            socket?.close()
        }
    }

    // --- Command polling: the dashboard's Start/Stop button for this device is the only thing
    // that turns the camera/mic on or off. See /command in server/app.py.
    private fun startCommandPollLoop() {
        serviceScope.launch {
            while (isActive) {
                val shouldStream = networkClient.checkShouldStream()
                if (shouldStream && !isStreaming) {
                    startStreaming()
                } else if (!shouldStream && isStreaming) {
                    stopStreaming()
                }
                delay(COMMAND_POLL_INTERVAL_MS)
            }
        }
    }

    private suspend fun getCameraProvider(): ProcessCameraProvider = suspendCancellableCoroutine { continuation ->
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({ continuation.resume(future.get()) }, ContextCompat.getMainExecutor(this))
    }

    // CameraX requires bindToLifecycle()/unbindAll() to be called on the main thread — but this
    // is invoked from the command-poll loop, which runs on Dispatchers.IO. withContext(Main)
    // hops over just for that call; everything else here can stay off the main thread.
    private suspend fun startStreaming() {
        val provider = cameraProvider ?: return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val resolutionSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
            )
            .build()
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(resolutionSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(cameraExecutor) { frame -> onLiveFrame(frame) }
        imageAnalysis = analysis

        withContext(Dispatchers.Main) {
            provider.unbindAll()
            provider.bindToLifecycle(this@CameraService, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
        }

        startAudioStreaming()
        isStreaming = true
        updateNotification(streaming = true)
    }

    private suspend fun stopStreaming() {
        withContext(Dispatchers.Main) {
            cameraProvider?.unbindAll()
        }
        imageAnalysis = null

        audioJob?.cancel()
        audioJob = null
        audioRecord?.let {
            it.stop()
            it.release()
        }
        audioRecord = null

        isStreaming = false
        updateNotification(streaming = false)
    }

    private fun onLiveFrame(frame: ImageProxy) {
        // frame.close() is in `finally` so it always runs, on every code path (including the
        // early return below) — CameraX will not deliver the next frame under
        // STRATEGY_KEEP_ONLY_LATEST until this one is closed, so skipping the close here would
        // stall the analyzer, not just leak memory.
        try {
            val now = System.currentTimeMillis()
            if (now - lastFrameSentAtMs < FRAME_INTERVAL_MS) {
                return
            }
            lastFrameSentAtMs = now

            val jpegBytes = yuv420888ToJpeg(frame, LIVE_FRAME_JPEG_QUALITY)
            // Fired asynchronously and NOT awaited here: the analyzer thread must stay free to
            // keep pace with the camera. If uploadFrame() were called synchronously, any WiFi
            // delay would stall this thread and, in turn, delay every frame after it — that
            // was the cause of the video lag/glitching.
            serviceScope.launch { networkClient.uploadFrame(jpegBytes) }
        } finally {
            frame.close()
        }
    }

    private fun yuv420888ToJpeg(image: ImageProxy, quality: Int): ByteArray {
        val width = image.width
        val height = image.height
        val nv21 = ByteArray(width * height + 2 * (width / 2) * (height / 2))

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        var pos = 0
        val yBuffer = yPlane.buffer
        for (row in 0 until height) {
            val rowStart = row * yPlane.rowStride
            for (col in 0 until width) {
                nv21[pos++] = yBuffer.get(rowStart + col * yPlane.pixelStride)
            }
        }

        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val chromaWidth = width / 2
        val chromaHeight = height / 2
        for (row in 0 until chromaHeight) {
            val rowStart = row * uPlane.rowStride
            for (col in 0 until chromaWidth) {
                val index = rowStart + col * uPlane.pixelStride
                nv21[pos++] = vBuffer.get(row * vPlane.rowStride + col * vPlane.pixelStride)
                nv21[pos++] = uBuffer.get(index)
            }
        }

        val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val out = ByteArrayOutputStream()
        yuvImage.compressToJpeg(Rect(0, 0, width, height), quality, out)
        return out.toByteArray()
    }

    private fun startAudioStreaming() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val minBufferSize = AudioRecord.getMinBufferSize(
            AUDIO_SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufferSize <= 0) {
            return
        }

        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            AUDIO_SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBufferSize * 2
        )
        audioRecord = record
        record.startRecording()

        audioJob = serviceScope.launch {
            val buffer = ByteArray(minBufferSize)
            while (isActive) {
                // record.read() blocks until the mic has this much audio ready — it must keep
                // running at the mic's real-time pace. Uploading synchronously here would let
                // any WiFi delay push this loop behind real time, and that lag would keep
                // growing (this was the cause of the audio lag/glitching).
                val bytesRead = record.read(buffer, 0, buffer.size)
                if (bytesRead > 0) {
                    val chunk = buffer.copyOf(bytesRead)
                    launch { networkClient.uploadAudioChunk(chunk) }
                }
            }
        }
    }

    override fun onDestroy() {
        // onDestroy() runs on the main thread, so calling CameraX directly here (unlike from
        // the background command-poll loop) is already safe without withContext — and it can't
        // call the suspend stopStreaming() anyway, since onDestroy() isn't a suspend function.
        cameraProvider?.unbindAll()
        audioJob?.cancel()
        audioRecord?.let {
            it.stop()
            it.release()
        }
        audioRecord = null

        serviceScope.cancel()
        cameraExecutor.shutdown()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
