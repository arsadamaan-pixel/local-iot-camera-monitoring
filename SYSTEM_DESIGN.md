# Local IoT Camera Monitoring System — System Design & Source Code

**MSc Thesis Proof-of-Concept**
Educational research in a controlled lab environment, on self-owned devices only, over a
private home WiFi network. Nothing in this system is exposed to the public internet.

---

## 1. Overview

Two components talk to each other, normally over the same local WiFi network:

1. **Android app** (Kotlin) — runs on the researcher's own phone(s). Streams live video and live
   audio from the phone's camera and microphone to the laptop, continuously, while a persistent
   "Camera Active" notification stays visible (Android foreground-service compliance and
   user-consent visibility). The app **auto-detects the server's address** on the local network
   (§10) so the researcher normally never has to type an IP in by hand.
2. **Flask server** (Python) — runs on the researcher's own laptop. Receives live streams from
   **one or more phones at once** (§9) and serves them to a browser dashboard in real time, one
   device card per phone.

There is no snapshot/photo-save feature — the system is live-view only. Remote access (viewing
from outside the local WiFi network) is optional and off by default — see §11.

---

## 2. System Architecture

```
┌─────────────────────────────┐              ┌──────────────────────────────┐
│      Android Phone (1..N)    │              │            Laptop            │
│                               │              │                               │
│  UDP listen :5052  ◀──────────┼── broadcast ─│  _broadcast_presence() (§10) │
│  auto-fills Server URL        │              │                               │
│                               │              │                               │
│  CameraX ImageAnalysis        │ POST /frame  │   Flask app.py                │
│  (~5 fps, 640x480 JPEG)  ─────┼─(X-Device-Id)▶│  devices[id].latest_frame    │
│                               │              │        │                      │
│  AudioRecord                  │ POST /audio  │        │ GET /stream          │
│  (16kHz mono 16-bit PCM) ─────┼─(X-Device-Id)▶│        │  ?device_id=...     │
│                               │              │        ▼   (MJPEG)            │
│  Foreground Service           │              │   Browser <img> per card      │
│  "Camera Active" notification │              │   (native, no JS needed)      │
│                               │              │                               │
│  device_id: stable UUID       │              │  devices[id].audio_queue      │
│  (SharedPreferences)          │              │        │                      │
│                               │              │        │ GET /audio-stream    │
│                               │              │        │  ?device_id=...      │
│                               │              │        ▼                      │
│                               │              │   Browser JS (Web Audio API,  │
│                               │              │   manual decode + scheduled   │
│                               │              │   playback, per card)         │
└─────────────────────────────┘              └──────────────────────────────┘
```

Video and audio are **two independent streams** — not frame-accurately synced. That trade-off is
what keeps both sides of the implementation simple (see §3). Every phone is identified by its own
stable `X-Device-Id`, so the server can hold a separate frame/audio-queue per phone (§9) and the
dashboard can show a grid of live cards instead of a single feed.

---

## 3. Design Decisions & Rationale

| Decision | Why |
|---|---|
| **MJPEG over HTTP for video** (not RTSP/WebRTC) | A `multipart/x-mixed-replace` MJPEG stream renders natively in a plain `<img src="/stream">` tag — no JS, no player library, no extra protocol stack. Simplest thing that works for a local dashboard. |
| **Raw PCM over HTTP + Web Audio API for audio** (not MP3/AAC encoding) | Avoids wiring up `MediaCodec` on the Android side (async buffer handling, ADTS framing — fiddly to get right and hard to debug without a full rebuild/install cycle each time). Moves the complexity to browser JS instead, which is easier to reason about and test. |
| **Foreground service, not background** | Android compliance requirement — a persistent, non-dismissable "Camera Active" notification is the user's guarantee that recording is visible and consented to. |
| **`threaded=True` on the Flask dev server** | `/stream` and `/audio-stream` each hold a connection open indefinitely. On a single-threaded dev server that would block every other request — including the phone's own `/frame` and `/audio` uploads — causing a deadlock. |
| **`android:usesCleartextTraffic="true"`** | The server is plain HTTP (no TLS) on the local network. Android's targetSdk 34 blocks cleartext traffic by default; without this flag, uploads fail *silently* (caught as `IOException`, no crash, no log) — this cost a real debugging session during development. |
| **`Theme.AppCompat.Light.NoActionBar`** | `MainActivity` extends `AppCompatActivity`, which requires an AppCompat theme. A plain platform theme (`@android:style/...`) crashes `setContentView()` on every single launch. |
| **In-memory only, nothing written to disk** | No snapshot feature means no accumulating image files — the server just holds the *latest* frame/chunk in memory and discards the rest. |
| **Bounded audio queue (`maxsize=50`), drop-on-full** | If no browser is listening, the phone must not be allowed to block on `/audio` POSTs or grow server memory without limit. |
| **Gradle wrapper pinned to 8.7, not 8.5** | The root `build.gradle.kts` declares Android Gradle Plugin (AGP) `8.5.0`, whose documented minimum required Gradle version is 8.7. Wrapper 8.5 would fail immediately with "Minimum supported Gradle version is 8.7." 8.7 is verified working (every build in this project has succeeded on it). |
| **Frame/audio-chunk uploads are fired asynchronously (`serviceScope.launch { ... }`), never awaited from the capture loop** | Originally each upload was a blocking `execute()` call made directly from the capture loop. Any WiFi round-trip delay stalled that thread, which stalled the *next* frame/audio read — causing exactly the video/audio lag and glitching seen during testing. Firing the upload as a fire-and-forget coroutine lets capture stay on the camera's/mic's real-time pace regardless of network latency. |
| **Device ID is a per-install UUID persisted in SharedPreferences, not a fresh UUID per launch** | If a phone got a new ID every time the app restarted, the dashboard would show a growing pile of "offline" ghost cards for the same physical phone instead of one card that goes online/offline. Generated once with `UUID.randomUUID()` and reused after that. |
| **Auto-discovery is UDP broadcast, not mDNS/NSD or a subnet IP-scan** | No new server dependency (`socket` is stdlib — no `zeroconf` package needed) and no `NsdManager` callback complexity on Android. A plain broadcast the server repeats every 2s, and a phone that listens for up to 4s on launch, is simple enough to debug directly with `nc`/a raw socket, which mattered while building it blind (no way to inspect a phone's mDNS resolver state from the laptop). |
| **Auto-discovery only helps on the local WiFi network** | UDP broadcasts don't cross networks. Remote access via Tailscale/ngrok (§11) still requires typing the URL in manually — this is a deliberate limitation, not a bug to fix. |
| **Server URL changes require Stop → Start, not a live reload** | `NetworkClient` resolves the base URL once, when `CameraService` is constructed. Making a change apply instantly to an already-running stream would need to rebuild the OkHttp client mid-stream for no real benefit in a PoC — Stop/Start already recreates it cleanly. |
| **Per-device state uses one dict entry with its own `frame_lock` and `audio_queue`, not one lock for everything** | A single global lock would serialize every phone's uploads through one bottleneck. Per-device locks let multiple phones upload concurrently without contending with each other — only concurrent access to the *same* phone's state is ever blocked. |

---

## 4. Component Breakdown

### 4.1 Android app (`android-app/`)

| File | Responsibility |
|---|---|
| `AndroidManifest.xml` | Permissions (`CAMERA`, `RECORD_AUDIO`, `INTERNET`, `FOREGROUND_SERVICE_CAMERA`, `FOREGROUND_SERVICE_MICROPHONE`, `POST_NOTIFICATIONS`), cleartext traffic flag, AppCompat theme, foreground service declaration (`foregroundServiceType="camera\|microphone"`). |
| `MainActivity.kt` | **Buttonless by design.** Requests runtime permissions, then immediately starts `CameraService` and shows one static status line ("Monitoring app running — control it from the dashboard"). No Server URL field, no Save/Find Server/Start/Stop buttons — every control lives on the laptop dashboard instead (see §9's Remote Access note on why this shifts the remote-URL problem into source code rather than a phone UI). |
| `CameraService.kt` | The always-on foreground service — this is where nearly all the "smart" logic actually lives, not `MainActivity.kt`. Generates/reuses a stable per-install `device_id` (UUID, in SharedPreferences) and passes it to `NetworkClient`. Runs three loops concurrently: (1) a discovery loop, re-probing for the LAN server every ~10-14s (§8); (2) a command-poll loop, checking `/command` every 3s for a Start/Stop instruction from the dashboard (§7); (3) when told to stream, binds CameraX `ImageAnalysis` (continuous low-res frames, ~5 fps, hand-converted YUV_420_888 → JPEG) and an `AudioRecord` read-loop, uploading both continuously. The persistent "Camera Active" notification is shown for the service's entire lifetime, whether idle or streaming. |
| `NetworkClient.kt` | Takes a `Context` + `deviceId`. On every call, tries the LAN base URL first (auto-discovered, or a hardcoded local fallback), then a hardcoded `REMOTE_SERVER_URL` if the LAN attempt fails (§9) — with a "sticky" cache of whichever succeeded last, so a settled phone doesn't re-probe a dead candidate every request. Thin OkHttp wrapper: `uploadFrame(bytes)` → `POST /frame`, `uploadAudioChunk(bytes)` → `POST /audio`, `checkShouldStream()` → `GET /command`, all carrying an `X-Device-Id` header. |
| `activity_main.xml` / `strings.xml` | Minimal UI: one status `TextView`, nothing else. |
| `build.gradle.kts` (app) | CameraX, OkHttp, Kotlin coroutines, lifecycle-service dependencies. minSdk 26, targetSdk 34. |

### 4.2 Flask server (`server/`)

| File | Responsibility |
|---|---|
| `app.py` | All routes (see §5). Holds per-device state in a dict (`device_id` → latest frame + its own lock, its own bounded audio queue, last-seen timestamp) — see §9. Broadcasts a UDP discovery packet every 2s in a background thread — see §10. Runs with `threaded=True`. |
| `templates/dashboard.html` | Polls `/devices` every 5s and renders one card per device — device ID, online/offline + last-seen, `<img src="/stream?device_id=...">` for live video, and its own "Start/Stop Audio" button. Audio playback state (Web Audio API `AudioContext`, `nextTime` cursor, PCM decode) is now keyed per device instead of one global set of variables — the decode/scheduling algorithm itself is unchanged from the single-device version. |
| `requirements.txt` | `flask` only. |

---

## 5. API / Endpoint Reference

| Endpoint | Method | Caller → Callee | Purpose |
|---|---|---|---|
| `/` | GET | Browser → Server | Renders the dashboard HTML shell (device grid is populated by JS). |
| `/devices` | GET | Browser → Server | JSON: `{"devices": [{"device_id", "last_seen_seconds_ago", "online"}, ...], "count": N}`. |
| `/frame` | POST | Phone → Server | One JPEG video frame (raw bytes body), `X-Device-Id` header required. Replaces that device's in-memory "latest frame". |
| `/stream?device_id=` | GET | Browser → Server | MJPEG `multipart/x-mixed-replace` stream for one device — serves its latest frame every 150ms. 404 if `device_id` is unknown. |
| `/audio` | POST | Phone → Server | One raw PCM audio chunk (raw bytes body), `X-Device-Id` header required. Enqueued onto that device's queue; dropped silently if full. |
| `/audio-stream?device_id=` | GET | Browser → Server | Chunked raw-PCM stream for one device, `application/octet-stream` — the browser decodes it itself. 404 if `device_id` is unknown. |

Discovery broadcast (not an HTTP endpoint): the server sends a UDP packet to `255.255.255.255:5052`
every 2s containing `{"service": "iot-camera-monitor", "http_port": 5051}` — see §10.

---

## 6. Full Source Code

### 6.1 Android — `AndroidManifest.xml`

```xml
<?xml version="1.0" encoding="utf-8"?>
<!-- This is for educational research in a controlled lab environment on self-owned devices only. -->
<manifest xmlns:android="http://schemas.android.com/apk/res/android">

    <uses-permission android:name="android.permission.CAMERA" />
    <uses-permission android:name="android.permission.RECORD_AUDIO" />
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_CAMERA" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />

    <uses-feature android:name="android.hardware.camera" android:required="true" />
    <uses-feature android:name="android.hardware.microphone" android:required="true" />

    <application
        android:allowBackup="true"
        android:icon="@android:drawable/sym_def_app_icon"
        android:label="IoT Camera Mon"
        android:theme="@style/Theme.AppCompat.Light.NoActionBar"
        android:usesCleartextTraffic="true">

        <activity
            android:name=".MainActivity"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>

        <!-- Foreground service only. Displays the persistent "Camera Active" notification
             for the whole time it streams live video and audio. -->
        <service
            android:name=".CameraService"
            android:foregroundServiceType="camera|microphone"
            android:exported="false" />

    </application>

</manifest>
```

### 6.2 Android — `MainActivity.kt`

```kotlin
package com.example.iotcameramon

// This is for educational research in a controlled lab environment on self-owned devices only.
// No controls live here on purpose: Start/Stop, Server URL, and Find Server all moved to the
// laptop dashboard (see SYSTEM_DESIGN.md). This screen's only job is to request permissions
// once and start the always-on CameraService, which then does everything else by itself —
// auto-discovering the server and waiting for a Start command from the dashboard.

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            startMonitoringService()
            statusText.text = getString(R.string.status_running)
        } else {
            statusText.text = getString(R.string.status_permission_denied)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)

        requestPermissionsThenStart()
    }

    private fun requestPermissionsThenStart() {
        val permissions = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val notGranted = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (notGranted.isEmpty()) {
            startMonitoringService()
            statusText.text = getString(R.string.status_running)
        } else {
            permissionLauncher.launch(notGranted.toTypedArray())
        }
    }

    private fun startMonitoringService() {
        val serviceIntent = Intent(this, CameraService::class.java)
        ContextCompat.startForegroundService(this, serviceIntent)
    }
}
```

### 6.3 Android — `CameraService.kt`

```kotlin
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
```

### 6.4 Android — `NetworkClient.kt`

```kotlin
package com.example.iotcameramon

// This is for educational research in a controlled lab environment on self-owned devices only.
// All requests stay on devices the researcher owns. When remote access is configured (see
// SYSTEM_DESIGN.md), requests may leave the local WiFi network — that is a deliberate,
// researcher-configured choice (REMOTE_SERVER_URL below), not the default.

import android.content.Context
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class NetworkClient(context: Context, private val deviceId: String) {

    companion object {
        // Fallback only, used until auto-discovery (see CameraService) finds the real server
        // on the local WiFi network. Port 5051 avoids the macOS AirPlay Receiver, which often
        // holds port 5000.
        const val DEFAULT_SERVER_BASE_URL = "http://192.168.1.100:5051"

        // Edited by hand in source, then the app rebuilt, for phones that need to reach the
        // server from outside the home WiFi (mobile data, a different WiFi network) — e.g. a
        // DuckDNS/No-IP hostname pointed at the home router, with port 5051 forwarded to the
        // laptop. Auto-discovery is LAN broadcast only and can never reach this on its own —
        // this is the deliberate manual step a researcher takes once, in code, for a remote
        // deployment. Leave blank ("") to disable the remote fallback entirely.
        const val REMOTE_SERVER_URL = ""

        private const val PREFS_NAME = "iot_camera_prefs"
        private const val KEY_SERVER_URL = "server_url"

        fun getSavedServerUrl(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getString(KEY_SERVER_URL, null)?.trim()?.takeIf { it.isNotEmpty() }
                ?: DEFAULT_SERVER_BASE_URL
        }

        fun saveServerUrl(context: Context, url: String) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SERVER_URL, url.trim())
                .apply()
        }
    }

    private val appContext = context.applicationContext

    // Sticky cache of whichever base URL last worked, so once a phone is settled on a network
    // it doesn't pay the LAN-attempt's connect-timeout on every single frame/chunk. Only
    // re-probed when the sticky one starts failing (e.g. the phone changed network).
    @Volatile
    private var lastWorkingBaseUrl: String? = null

    // Video frames and audio chunks upload concurrently (see CameraService), all to the same
    // host — OkHttp's default of 5 concurrent requests per host would queue them up under
    // load, so it's raised here. Timeouts are tightened too: on a healthy link a live-view
    // upload should complete in well under a second, so a stuck request should fail fast and
    // free its slot rather than sit for the old 5-10s default.
    private val client = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = 16 })
        .connectTimeout(2, TimeUnit.SECONDS)
        .writeTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    // LAN URL first (auto-discovered, or the hardcoded local fallback), then the researcher's
    // remote URL if one is set. The last URL that actually worked is tried first so a settled
    // phone doesn't keep re-probing a dead candidate on every call.
    private fun candidateBaseUrls(): List<String> {
        val lan = getSavedServerUrl(appContext).trimEnd('/')
        val remote = REMOTE_SERVER_URL.trim().trimEnd('/')
        val all = if (remote.isNotEmpty() && remote != lan) listOf(lan, remote) else listOf(lan)

        val sticky = lastWorkingBaseUrl
        return if (sticky != null && sticky in all) {
            listOf(sticky) + all.filter { it != sticky }
        } else {
            all
        }
    }

    // Sends one low-resolution live-view frame. Used continuously while monitoring runs.
    fun uploadFrame(bytes: ByteArray): Boolean {
        for (base in candidateBaseUrls()) {
            try {
                val request = Request.Builder()
                    .url("$base/frame")
                    .header("X-Device-Id", deviceId)
                    .post(bytes.toRequestBody("image/jpeg".toMediaType()))
                    .build()

                client.newCall(request).execute().use {
                    if (it.isSuccessful) {
                        lastWorkingBaseUrl = base
                        return true
                    }
                }
            } catch (e: IOException) {
                // Try the next candidate base URL, if any.
            }
        }
        return false
    }

    // Sends one raw 16-bit PCM mono audio chunk. Used continuously while monitoring runs.
    fun uploadAudioChunk(bytes: ByteArray): Boolean {
        for (base in candidateBaseUrls()) {
            try {
                val request = Request.Builder()
                    .url("$base/audio")
                    .header("X-Device-Id", deviceId)
                    .post(bytes.toRequestBody("application/octet-stream".toMediaType()))
                    .build()

                client.newCall(request).execute().use {
                    if (it.isSuccessful) {
                        lastWorkingBaseUrl = base
                        return true
                    }
                }
            } catch (e: IOException) {
                // Try the next candidate base URL, if any.
            }
        }
        return false
    }

    // Checks the endpoint for a Start/Stop command set from the dashboard. There are no buttons
    // on the phone itself — this is the only thing that decides whether CameraService should be
    // actively streaming right now.
    fun checkShouldStream(): Boolean {
        for (base in candidateBaseUrls()) {
            try {
                val request = Request.Builder()
                    .url("$base/command")
                    .header("X-Device-Id", deviceId)
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        lastWorkingBaseUrl = base
                        val body = response.body?.string() ?: return false
                        return JSONObject(body).optBoolean("should_stream", false)
                    }
                }
            } catch (e: IOException) {
                // Try the next candidate base URL, if any.
            }
        }
        return false
    }
}
```

### 6.5 Android — `activity_main.xml`

```xml
<?xml version="1.0" encoding="utf-8"?>
<!-- This is for educational research in a controlled lab environment on self-owned devices only. -->
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:orientation="vertical"
    android:gravity="center"
    android:padding="24dp">

    <TextView
        android:id="@+id/statusText"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:textSize="20sp"
        android:text="@string/status_stopped" />

    <TextView
        android:id="@+id/ipText"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:layout_marginTop="8dp"
        android:textSize="14sp" />

    <EditText
        android:id="@+id/serverUrlInput"
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:layout_marginTop="24dp"
        android:hint="@string/server_url_hint"
        android:inputType="textUri"
        android:singleLine="true" />

    <Button
        android:id="@+id/saveUrlButton"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:layout_marginTop="8dp"
        android:text="@string/save_url_button" />

    <Button
        android:id="@+id/findServerButton"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:layout_marginTop="8dp"
        android:text="@string/find_server_button" />

    <Button
        android:id="@+id/startButton"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:layout_marginTop="24dp"
        android:text="@string/start_button" />

    <Button
        android:id="@+id/stopButton"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:layout_marginTop="8dp"
        android:text="@string/stop_button" />

</LinearLayout>
```

### 6.6 Android — `strings.xml`

```xml
<?xml version="1.0" encoding="utf-8"?>
<!-- This is for educational research in a controlled lab environment on self-owned devices only. -->
<resources>
    <string name="app_name">IoT Camera Mon</string>
    <string name="status_stopped">Monitoring Stopped</string>
    <string name="status_ready">Monitoring Active</string>
    <string name="status_active">Monitoring Active</string>
    <string name="status_permission_denied">Permissions required to start monitoring</string>
    <string name="server_ip_label">Server: %1$s</string>
    <string name="server_url_hint">Server URL (e.g. http://192.168.1.100:5051)</string>
    <string name="save_url_button">Save</string>
    <string name="server_url_saved">Server URL saved. Stop and Start again to apply it.</string>
    <string name="server_url_empty_error">Enter a server URL first</string>
    <string name="find_server_button">🔍 Find Server</string>
    <string name="finding_server">Looking for server on this WiFi network…</string>
    <string name="server_found">Server found: %1$s</string>
    <string name="server_not_found">No server found automatically — enter the URL manually</string>
    <string name="start_button">Start</string>
    <string name="stop_button">Stop</string>
</resources>
```

### 6.7 Android — `app/build.gradle.kts`

```kotlin
// This is for educational research in a controlled lab environment on self-owned devices only.

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.iotcameramon"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.iotcameramon"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    // CameraX
    implementation("androidx.camera:camera-core:1.3.4")
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.camera:camera-view:1.3.4")

    // Lifecycle support for the foreground service (CameraX needs a LifecycleOwner)
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")

    // Networking
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
```

### 6.8 Android — root `build.gradle.kts` / `settings.gradle.kts` / `gradle.properties`

```kotlin
// build.gradle.kts (root)
// This is for educational research in a controlled lab environment on self-owned devices only.

plugins {
    id("com.android.application") version "8.5.0" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
}
```

```kotlin
// settings.gradle.kts
// This is for educational research in a controlled lab environment on self-owned devices only.

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "IoT Camera Mon"
include(":app")
```

```properties
# gradle.properties
# This is for educational research in a controlled lab environment on self-owned devices only.
android.useAndroidX=true
```

### 6.9 Server — `app.py`

```python
"""
This is for educational research in a controlled lab environment on self-owned devices only.
All devices are owned by the author. By default this runs on a private home WiFi network;
if remote access is configured (see SYSTEM_DESIGN.md), the researcher has deliberately chosen
to expose this server beyond the local network and accepts that trade-off.
The persistent "Camera Active" notification on the Android app ensures full user
consent and visibility while it runs.
"""
import json
import os
import queue
import socket
import threading
import time
from pathlib import Path

from flask import Flask, Response, jsonify, render_template, request

HTTP_PORT = 5051
DISCOVERY_PORT = 5052
DISCOVERY_INTERVAL_SECONDS = 2

app = Flask(__name__)

# Nothing is currently saved to disk (video/audio are memory-only, see below), but the
# folder is created up front so it's ready if a future feature needs to write files here.
os.makedirs(Path(__file__).resolve().parent / "static", exist_ok=True)

# A device is considered offline once this many seconds pass with no upload from it.
DEVICE_ONLINE_TIMEOUT_SECONDS = 10
AUDIO_QUEUE_MAXSIZE = 50

# Multi-device state: device_id -> { latest_frame, frame_lock, audio_queue, last_seen }.
# Never written to disk — same in-memory-only design as the single-device version, just keyed
# per device now.
_devices_lock = threading.Lock()
_devices = {}


def _get_or_create_device(device_id):
    with _devices_lock:
        device = _devices.get(device_id)
        if device is None:
            device = {
                "latest_frame": None,
                "frame_lock": threading.Lock(),
                "audio_queue": queue.Queue(maxsize=AUDIO_QUEUE_MAXSIZE),
                "last_seen": time.time(),
                # Phone-side streaming is controlled entirely from the dashboard now (see
                # /command below) — a phone connects, sits idle, and only turns its camera/mic
                # on once the researcher clicks Start for that device card.
                "streaming_enabled": False,
            }
            _devices[device_id] = device
        return device


def _get_device(device_id):
    with _devices_lock:
        return _devices.get(device_id)


def _device_summaries():
    now = time.time()
    with _devices_lock:
        items = list(_devices.items())

    summaries = []
    for device_id, device in items:
        age = now - device["last_seen"]
        summaries.append({
            "device_id": device_id,
            "last_seen_seconds_ago": round(age, 1),
            "online": age <= DEVICE_ONLINE_TIMEOUT_SECONDS,
            "streaming_enabled": device["streaming_enabled"],
        })
    summaries.sort(key=lambda d: d["device_id"])
    return summaries


@app.route("/")
def dashboard():
    return render_template("dashboard.html")


@app.route("/devices")
def devices():
    summaries = _device_summaries()
    return jsonify({"devices": summaries, "count": len(summaries)})


@app.route("/frame", methods=["POST"])
def receive_frame():
    device_id = request.headers.get("X-Device-Id")
    if not device_id:
        return jsonify({"error": "missing X-Device-Id header"}), 400

    data = request.get_data()
    if not data:
        return jsonify({"error": "empty frame"}), 400

    device = _get_or_create_device(device_id)
    with device["frame_lock"]:
        device["latest_frame"] = data
    device["last_seen"] = time.time()

    return jsonify({"status": "ok"}), 200


def _generate_mjpeg(device):
    boundary = b"frame"
    while True:
        with device["frame_lock"]:
            frame = device["latest_frame"]
        if frame is not None:
            yield (
                b"--" + boundary + b"\r\n"
                b"Content-Type: image/jpeg\r\n"
                b"Content-Length: " + str(len(frame)).encode() + b"\r\n\r\n" +
                frame + b"\r\n"
            )
        time.sleep(0.15)


@app.route("/stream")
def stream():
    device_id = request.args.get("device_id")
    if not device_id:
        return jsonify({"error": "device_id query parameter is required"}), 400

    device = _get_device(device_id)
    if device is None:
        return jsonify({"error": "unknown device_id"}), 404

    return Response(
        _generate_mjpeg(device),
        mimetype="multipart/x-mixed-replace; boundary=frame",
    )


@app.route("/audio", methods=["POST"])
def receive_audio():
    device_id = request.headers.get("X-Device-Id")
    if not device_id:
        return jsonify({"error": "missing X-Device-Id header"}), 400

    data = request.get_data()
    if not data:
        return jsonify({"error": "empty audio chunk"}), 400

    device = _get_or_create_device(device_id)
    try:
        device["audio_queue"].put_nowait(data)
    except queue.Full:
        pass  # No one is listening yet; drop the chunk instead of blocking the phone.
    device["last_seen"] = time.time()

    return jsonify({"status": "ok"}), 200


def _generate_audio(device):
    while True:
        yield device["audio_queue"].get()


@app.route("/audio-stream")
def audio_stream():
    device_id = request.args.get("device_id")
    if not device_id:
        return jsonify({"error": "device_id query parameter is required"}), 400

    device = _get_device(device_id)
    if device is None:
        return jsonify({"error": "unknown device_id"}), 404

    # Raw 16-bit PCM, mono, 16kHz. The dashboard decodes and schedules playback itself
    # via the Web Audio API, so this is not a browser-native audio MIME type.
    return Response(
        _generate_audio(device),
        mimetype="application/octet-stream",
    )


@app.route("/command", methods=["GET", "POST"])
def command():
    if request.method == "GET":
        # The phone polls this every few seconds. Registers the device (idle, not streaming)
        # even before the researcher clicks Start — that's how a freshly-installed phone shows
        # up on the dashboard with nothing manually configured on it.
        device_id = request.headers.get("X-Device-Id")
        if not device_id:
            return jsonify({"error": "missing X-Device-Id header"}), 400

        device = _get_or_create_device(device_id)
        device["last_seen"] = time.time()
        return jsonify({"should_stream": device["streaming_enabled"]})

    # POST: the dashboard's Start/Stop button for one device card.
    payload = request.get_json(silent=True) or {}
    device_id = payload.get("device_id")
    action = payload.get("action")
    if not device_id or action not in ("start", "stop"):
        return jsonify({"error": "device_id and action ('start' or 'stop') are required"}), 400

    device = _get_or_create_device(device_id)
    device["streaming_enabled"] = (action == "start")
    return jsonify({"status": "ok", "streaming_enabled": device["streaming_enabled"]})


def _broadcast_presence():
    # Lets the Android app auto-detect this server's IP on the local WiFi network, instead of
    # the user having to type it in by hand. This is LAN broadcast only — it does not, and
    # cannot, help a phone connect over a remote-access tunnel (Tailscale/ngrok); that still
    # needs the URL entered manually (see SYSTEM_DESIGN.md).
    payload = json.dumps({"service": "iot-camera-monitor", "http_port": HTTP_PORT}).encode()
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    try:
        while True:
            try:
                sock.sendto(payload, ("255.255.255.255", DISCOVERY_PORT))
            except OSError:
                pass  # No network interface available right now; just retry next interval.
            time.sleep(DISCOVERY_INTERVAL_SECONDS)
    finally:
        sock.close()


if __name__ == "__main__":
    threading.Thread(target=_broadcast_presence, daemon=True).start()

    # By default this binds on the local home WiFi network only. See SYSTEM_DESIGN.md for how
    # to add remote access (Tailscale/ngrok) if the researcher deliberately wants that.
    # Port 5051 avoids the macOS AirPlay Receiver, which often holds port 5000.
    # threaded=True is required: /stream and /audio-stream each hold a connection open
    # indefinitely, and would otherwise block every other request (including the phones'
    # /frame and /audio uploads) on a single-threaded dev server.
    app.run(host="0.0.0.0", port=HTTP_PORT, debug=False, threaded=True)
```

### 6.10 Server — `templates/dashboard.html`

```html
<!-- This is for educational research in a controlled lab environment on self-owned devices only. -->
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="UTF-8">
    <title>IoT Camera Monitoring Dashboard</title>
    <style>
        body {
            font-family: sans-serif;
            text-align: center;
            background: #111;
            color: #eee;
            padding: 20px;
        }
        #deviceCount {
            font-size: 18px;
            margin: 12px 0 28px;
        }
        .grid {
            display: flex;
            flex-wrap: wrap;
            justify-content: center;
            gap: 20px;
        }
        .device-card {
            background: #1a1a1a;
            border: 1px solid #333;
            border-radius: 8px;
            padding: 12px;
            width: 340px;
        }
        .device-card.offline {
            opacity: 0.5;
        }
        .device-id {
            font-size: 12px;
            color: #888;
            word-break: break-all;
        }
        .last-seen {
            font-size: 12px;
            color: #6c6;
            margin-top: 4px;
        }
        .device-card.offline .last-seen {
            color: #c66;
        }
        .streaming-state {
            font-size: 12px;
            margin-top: 2px;
        }
        .streaming-state.on {
            color: #6c6;
        }
        .streaming-state.off {
            color: #999;
        }
        .stream-controls button.stop {
            background: #5a2020;
            color: #eee;
        }
        img {
            max-width: 100%;
            border: 2px solid #444;
            margin-top: 8px;
        }
        button {
            padding: 6px 14px;
            font-size: 14px;
            margin-top: 10px;
        }
        .empty-state {
            color: #888;
            margin-top: 40px;
        }
    </style>
</head>
<body>
    <h1>Camera Monitoring Dashboard</h1>
    <div id="deviceCount">Connected Devices: 0</div>

    <div id="deviceGrid" class="grid"></div>
    <p id="emptyState" class="empty-state" hidden>No devices have connected yet.</p>

    <script>
        const SAMPLE_RATE = 16000;
        const JITTER_BUFFER_SECONDS = 0.15; // small cushion against network jitter
        const audioStates = {}; // device_id -> playback state

        function escapeHtml(text) {
            const div = document.createElement('div');
            div.textContent = text;
            return div.innerHTML;
        }

        function renderDevices(devices) {
            const grid = document.getElementById('deviceGrid');
            const emptyState = document.getElementById('emptyState');
            document.getElementById('deviceCount').textContent = 'Connected Devices: ' + devices.length;
            emptyState.hidden = devices.length > 0;

            const currentIds = new Set(devices.map(d => d.device_id));

            // A device that disappeared from /devices: stop its audio and remove its card.
            for (const id of Object.keys(audioStates)) {
                if (!currentIds.has(id)) {
                    stopAudio(id);
                }
            }
            document.querySelectorAll('.device-card').forEach(card => {
                const id = card.dataset.deviceId;
                if (!currentIds.has(id)) {
                    card.remove();
                }
            });

            devices.forEach(device => {
                let card = document.getElementById('card-' + device.device_id);
                if (!card) {
                    card = document.createElement('div');
                    card.id = 'card-' + device.device_id;
                    card.className = 'device-card';
                    card.dataset.deviceId = device.device_id;
                    card.innerHTML =
                        '<div class="device-id">' + escapeHtml(device.device_id) + '</div>' +
                        '<div class="last-seen"></div>' +
                        '<div class="streaming-state"></div>' +
                        '<div class="stream-controls">' +
                        '<button class="start" onclick="setDeviceStreaming(\'' + device.device_id + '\', \'start\')">▶ Start</button> ' +
                        '<button class="stop" onclick="setDeviceStreaming(\'' + device.device_id + '\', \'stop\')">⏹ Stop</button>' +
                        '</div>' +
                        '<img src="/stream?device_id=' + encodeURIComponent(device.device_id) + '" alt="Live stream" />' +
                        '<div>' +
                        '<button onclick="toggleAudio(\'' + device.device_id + '\')" id="audioButton-' + device.device_id + '">🔊 Start Audio</button>' +
                        '</div>' +
                        '<p id="audioStatus-' + device.device_id + '"></p>';
                    grid.appendChild(card);
                }
                card.classList.toggle('offline', !device.online);
                card.querySelector('.last-seen').textContent = device.online
                    ? 'Online'
                    : ('Last seen ' + device.last_seen_seconds_ago + 's ago');

                const stateEl = card.querySelector('.streaming-state');
                stateEl.textContent = device.streaming_enabled ? '● Streaming' : '○ Idle';
                stateEl.className = 'streaming-state ' + (device.streaming_enabled ? 'on' : 'off');
            });
        }

        function setDeviceStreaming(deviceId, action) {
            fetch('/command', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ device_id: deviceId, action: action })
            })
                .then(() => refreshDevices())
                .catch(() => {});
        }

        function refreshDevices() {
            fetch('/devices')
                .then(response => response.json())
                .then(data => renderDevices(data.devices))
                .catch(() => {});
        }

        function toggleAudio(deviceId) {
            const state = audioStates[deviceId];
            if (state && state.running) {
                stopAudio(deviceId);
            } else {
                startAudio(deviceId);
            }
        }

        async function startAudio(deviceId) {
            const button = document.getElementById('audioButton-' + deviceId);
            const status = document.getElementById('audioStatus-' + deviceId);
            if (!button || !status) return;

            const state = {
                ctx: new (window.AudioContext || window.webkitAudioContext)({ sampleRate: SAMPLE_RATE }),
                nextTime: 0,
                leftover: null,
                reader: null,
                running: true,
            };
            // Start slightly in the future rather than exactly "now" — gives incoming chunks
            // a small cushion so a slightly-late chunk doesn't cause an audible gap.
            state.nextTime = state.ctx.currentTime + JITTER_BUFFER_SECONDS;
            audioStates[deviceId] = state;

            button.textContent = '🔇 Stop Audio';
            status.textContent = 'Connecting...';

            try {
                const response = await fetch('/audio-stream?device_id=' + encodeURIComponent(deviceId));
                state.reader = response.body.getReader();
                status.textContent = 'Live audio playing';

                while (state.running) {
                    const { value, done } = await state.reader.read();
                    if (done) break;
                    if (value && value.length > 0) {
                        playPcmChunk(state, value);
                    }
                }
            } catch (err) {
                if (status) status.textContent = 'Audio stopped: ' + err.message;
            }
        }

        function stopAudio(deviceId) {
            const state = audioStates[deviceId];
            if (!state) return;
            state.running = false;
            delete audioStates[deviceId];

            const button = document.getElementById('audioButton-' + deviceId);
            const status = document.getElementById('audioStatus-' + deviceId);
            if (button) button.textContent = '🔊 Start Audio';
            if (status) status.textContent = '';

            if (state.reader) {
                state.reader.cancel();
            }
            if (state.ctx) {
                state.ctx.close();
            }
        }

        function playPcmChunk(state, bytes) {
            let data = bytes;
            if (state.leftover !== null) {
                const merged = new Uint8Array(state.leftover.length + data.length);
                merged.set(state.leftover, 0);
                merged.set(data, state.leftover.length);
                data = merged;
                state.leftover = null;
            }
            if (data.length % 2 !== 0) {
                state.leftover = data.slice(data.length - 1);
                data = data.slice(0, data.length - 1);
            }
            if (data.length === 0) return;

            const sampleCount = data.length / 2;
            const audioBuffer = state.ctx.createBuffer(1, sampleCount, SAMPLE_RATE);
            const channelData = audioBuffer.getChannelData(0);
            const view = new DataView(data.buffer, data.byteOffset, data.byteLength);
            for (let i = 0; i < sampleCount; i++) {
                channelData[i] = view.getInt16(i * 2, true) / 32768;
            }

            const source = state.ctx.createBufferSource();
            source.buffer = audioBuffer;
            source.connect(state.ctx.destination);

            const startAt = Math.max(state.nextTime, state.ctx.currentTime);
            source.start(startAt);
            state.nextTime = startAt + audioBuffer.duration;
        }

        refreshDevices();
        setInterval(refreshDevices, 5000);
    </script>
</body>
</html>
```

### 6.11 Server — `requirements.txt`

```
# This is for educational research in a controlled lab environment on self-owned devices only.
flask
```

### 6.12 Android — `gradle/wrapper/gradle-wrapper.properties`

```properties
distributionBase=GRADLE_USER_HOME
distributionPath=wrapper/dists
distributionUrl=https\://services.gradle.org/distributions/gradle-8.7-bin.zip
networkTimeout=10000
retries=0
retryBackOffMs=500
validateDistributionUrl=true
zipStoreBase=GRADLE_USER_HOME
zipStorePath=wrapper/dists
```

Pinned to **8.7**, not 8.5 — see the Gradle wrapper row in §3 for why.

---

## 7. Multi-Device Support

Multiple phones can stream to the same laptop at once. Each phone identifies itself with a
stable `device_id` (a UUID generated once with `UUID.randomUUID()` in `CameraService`, persisted
in SharedPreferences, and sent as an `X-Device-Id` header on every `/frame` and `/audio` request).

Server-side, `app.py` keeps one dict, `_devices`, keyed by `device_id`. Each entry holds:

- `latest_frame` + its own `frame_lock` — mirrors the single-device design, just one per phone.
- `audio_queue` — its own bounded `queue.Queue`, same drop-on-full policy as before.
- `last_seen` — updated on every `/frame` or `/audio` upload; a device is "online" while
  `time.time() - last_seen <= DEVICE_ONLINE_TIMEOUT_SECONDS` (10s).

A device is created the moment its first `/frame` or `/audio` upload arrives — there is no
separate registration step. `GET /devices` returns the current roster as JSON; the dashboard
polls it every 5s and adds/removes/greys-out cards to match, without a full page reload.

`GET /stream` and `GET /audio-stream` both require a `?device_id=` query parameter now and 404 if
that ID isn't known — every card's `<img>` and audio button point at its own device's stream, so
concurrent phones never see or hear each other's feed. Per-device locks (rather than one global
lock) mean two phones uploading at the same moment don't block each other.

---

## 8. Auto-Discovery (Local WiFi Only)

The phone finds the server's IP automatically, with **no UI and nothing to type** — the phone
app has no Server URL field, no Save button, no Find Server button. Everything in this section
runs silently inside `CameraService`, in the background, for as long as the app is installed.

**Server** (`app.py`, `_broadcast_presence`): every 2 seconds, from a background daemon thread
started before `app.run()`, sends `{"service": "iot-camera-monitor", "http_port": 5051}` as a
UDP packet to `255.255.255.255:5052`.

**Phone** (`CameraService.kt`, `startDiscoveryLoop` / `discoverServerUrl`): opens a
`DatagramSocket` bound to port 5052, listens up to 4 seconds for a packet, reads the sender's IP
off the packet itself (`packet.address`) and the port out of the JSON body, and if both are
present, saves `http://<sender-ip>:<port>` as the Server URL. This repeats roughly every 10-14
seconds for the service's entire lifetime — not just once on launch — so it keeps working even
if the laptop's server starts after the phone does, or the laptop's IP changes later (DHCP
renewal). This is LAN broadcast only; it cannot reach across networks (mobile data, a different
WiFi) — that's what §9 covers.

---

## 9. Remote Access Setup Guide

### Objective

Let the Android phone reach the Flask server over mobile data (4G/5G) — not just the home WiFi
— **without changing the app's UI**. The phone stays buttonless: no Server URL field, no Save
button, nothing to type on the phone at all. The only thing that changes is one constant in
source, edited once by the researcher, before rebuilding the APK.

This is optional and off by default. Auto-discovery (§8) already covers the home-WiFi case with
zero setup; this section is only needed for phones that must connect from *outside* that network.

### Step 1 — Install cloudflared and log in

```bash
brew install cloudflared      # macOS; see developers.cloudflare.com for other OSes
cloudflared tunnel login
```

The login command opens a browser to your Cloudflare account. Pick the domain you want to use
(this requires owning a domain and having added it to a free Cloudflare account — Cloudflare
becomes that domain's DNS provider). No router configuration is involved anywhere in this path —
that is the main advantage over Step 2's alternative.

### Step 2 — Create the tunnel and route a subdomain to it

```bash
cloudflared tunnel create iot-camera-mon
cloudflared tunnel route dns iot-camera-mon iot-camera.yourdomain.example.com
```

The first command writes a credentials file under `~/.cloudflared/`; the second adds a DNS
record for your chosen subdomain pointing at the tunnel. Then create `~/.cloudflared/config.yml`:

```yaml
tunnel: <tunnel-id-printed-by-the-create-command>
credentials-file: /Users/you/.cloudflared/<tunnel-id>.json

ingress:
  - hostname: iot-camera.yourdomain.example.com
    service: http://localhost:5051
  - service: http_status:404
```

### Step 3 — Run the tunnel

```bash
cloudflared tunnel run iot-camera-mon
```

This must be running (alongside `python3 app.py`) whenever remote access is needed — it is not a
one-time setup, it is a process that stays up, same as the Flask server itself. `server/start.command`
already knows how to start it automatically: set `CLOUDFLARE_TUNNEL_NAME="iot-camera-mon"` near
the top of that script once Steps 1–2 are done, and one double-click starts both.

Verify it end-to-end before touching the app:

```bash
curl -s -o /dev/null -w "%{http_code}\n" https://iot-camera.yourdomain.example.com/
# should print 200
```

### Step 4 — Android app configuration

Edit `NetworkClient.kt`:

```kotlin
const val REMOTE_SERVER_URL = "https://iot-camera.yourdomain.example.com"
```

HTTPS, not HTTP — Cloudflare terminates TLS at its edge and forwards plain HTTP to
`localhost:5051` internally (see the `config.yml` above), so the phone always talks HTTPS
regardless of the local server having no TLS of its own. Then rebuild and reinstall:

```bash
cd android-app
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

That's it — no other file changes. At runtime, every request (`uploadFrame`, `uploadAudioChunk`,
`checkShouldStream`) tries the LAN URL first (auto-discovered, or the local fallback default),
and only falls back to `REMOTE_SERVER_URL` if that fails — see `candidateBaseUrls()` in
`NetworkClient.kt`. Once a URL works, it's cached (`lastWorkingBaseUrl`) and tried first on
subsequent calls, so a settled phone isn't stuck re-probing a dead candidate on every frame. Any
phone with this APK now works both at home (auto-discovery) and on mobile data (this fallback),
with nothing to configure on the phone itself — matching the "just install it" requirement.

### ⚠️ Security Warning — and how to actually close it

**A bare Cloudflare Tunnel has no authentication.** Anyone who finds
`iot-camera.yourdomain.example.com` — by guessing, by scanning, or by being told the URL — can
open the dashboard and watch the live camera and listen to the live microphone feed. There is no
login, no password, no access control of any kind by default.

**Fix this with Cloudflare Access (Zero Trust) — free, and it's the recommended default for this
project, not an optional extra:**

1. Open [one.dash.cloudflare.com](https://one.dash.cloudflare.com/) (first visit asks you to pick
   a team name — anything works, it doesn't affect the URL).
2. **Access → Applications → Add an application → Self-hosted.**
3. Destination: subdomain `iot-camera`, domain `yourdomain.example.com` (the same one from Step 2).
4. Add a policy: Action **Allow**, rule **Emails** → your own email address only.
5. Create the application.

From then on, `https://iot-camera.yourdomain.example.com` redirects to a Cloudflare-hosted login
page first — only the email(s) in the policy can get through, verified by a one-time code sent to
that address. This does not require any change to `app.py`, `dashboard.html`, or the Android app —
Cloudflare enforces it entirely at its edge, in front of the tunnel.

With Access configured, the remaining caveats are minor rather than critical:
- Session duration (default 24h) means a logged-in browser stays in without re-verifying — fine
  for a demo, worth shortening for anything longer-lived.
- Still don't leave `cloudflared`/`app.py` running indefinitely out of habit — stop them when
  you're done, same as you'd close any other remote-access session.

### Alternatives (not the primary path, but documented for completeness)

- **DuckDNS + router port-forwarding** — free, no Cloudflare account or owned domain needed, but
  requires editing your router's admin page (Port Forwarding, and ideally a DHCP reservation so
  the forwarded IP doesn't drift after a reboot) and provides no equivalent to Cloudflare
  Access — you'd need to add your own authentication (Flask-Login, or a shared-secret check on
  every route) to get comparable protection. Worth it only if you specifically want to avoid
  depending on Cloudflare.
- **Tailscale** — a private mesh VPN, arguably even more private than Access (no public DNS
  record at all), but requires installing and signing into Tailscale on every phone — which sits
  outside this project's buttonless design, so it's not the recommended default. Same idea: find
  the laptop's Tailscale IP (`tailscale ip -4`) and set `REMOTE_SERVER_URL` to it.
- **ngrok** (`ngrok http 5051`) — quick to try, but its free-tier URL changes every restart,
  which doesn't suit a hardcoded constant well. Fine for a one-off quick test; not recommended
  for the viva itself.

### What does NOT change

Sideloading the APK is unaffected either way — it is still installed manually via
`adb install` (or by copying the APK to the phone and opening it), exactly as before. **This
project deliberately does not implement silent/automatic APK installation via WhatsApp, a
download link, or any other channel** — standard Android has no supported way to do that without
root, and building toward it would work against Android's security model rather than with it.

---

## 10. Setup & Run Instructions

**Laptop (server) — one-time setup:**
```bash
cd server
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
```

**Laptop (server) — every time you want to run it:** double-click `server/start.command` in
Finder (or run `./start.command` from a terminal). It activates the venv, starts `python3 app.py`,
starts the Cloudflare Tunnel too if `CLOUDFLARE_TUNNEL_NAME` is set (§9), and opens the dashboard
in the default browser automatically. There is no separate manual `python3 app.py` step needed
day-to-day — that's only for the one-time setup above.

**Phone (Android app):** the app has no Server URL field, no Start/Stop button, and nothing to
configure — it is buttonless by design (§4.1). Install once:

```bash
cd android-app
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Grant Camera, Microphone, and Notification permissions on first launch — that's the only
interaction the phone ever needs. From then on the app auto-discovers the laptop on the local
WiFi (§8), or falls back to `REMOTE_SERVER_URL` if one is configured (§9), and sits idle waiting
for a Start command. All actual control — starting and stopping the stream for each device — is
done from the dashboard, not the phone.

**View the dashboard:** `start.command` already opens `http://localhost:5051` automatically; from
another device on the same WiFi, open `http://<laptop-ip>:5051` instead. Every phone that has the
app installed and permissions granted appears as its own card, with **▶ Start** / **⏹ Stop**
buttons to control that device's stream remotely.

---

## 11. Known Limitations

- Video and audio are not frame-accurately synced (two independent streams).
- Per-device audio is single-viewer: a device's audio queue is drained by whichever browser tab
  reads it first — if two tabs listen to the *same* device's audio simultaneously, they split the
  stream between them rather than both hearing everything. (Video has no such limit — MJPEG just
  re-reads the latest frame, so any number of tabs can watch the same device's video at once.)
- Flask's development server (`app.run`) is used as-is — not a production WSGI server, which is
  appropriate for a local single-user lab PoC but would need `waitress`/`gunicorn` for anything
  beyond that.
- Live frame JPEG quality is deliberately low (quality 50, 640×480) to keep local WiFi bandwidth
  and phone battery usage reasonable.
- No authentication anywhere in the system — acceptable on an isolated home WiFi, a real risk if
  remote access (§9) is turned on. See the security note in §9 before doing that.
- Offline devices are never removed from `_devices` — a phone that goes offline keeps its (greyed
  out) card on the dashboard indefinitely rather than disappearing. Acceptable for a short lab
  session; a long-running deployment would want to prune old entries.

---

## 12. Ethical & Compliance Notes

- All devices are owned by the researcher. By default everything stays on their own private home
  WiFi; if remote access (§9) is turned on, that is a deliberate, informed choice by the
  researcher, not a default behavior of the system.
- The Android foreground service displays a persistent, non-dismissable notification
  ("Camera Active") for its entire runtime — full visibility and consent by design.
- The server binds `0.0.0.0` intentionally (LAN-only reachability for the phone(s)) but is not
  exposed to the public internet by default, and carries no authentication because it is not
  intended to be reachable outside the researcher's own local network under normal use.
- No silent or automatic APK installation is implemented anywhere in this project (see §9) — every
  install is a deliberate, visible action by the researcher (`adb install` or manual sideload).
