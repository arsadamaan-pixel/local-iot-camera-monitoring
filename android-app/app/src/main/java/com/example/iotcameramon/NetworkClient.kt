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
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class NetworkClient(context: Context, private val deviceId: String) {

    companion object {
        // Fallback only, used until auto-discovery (see CameraService) finds the real server
        // on the local WiFi network. Port 5051 avoids the macOS AirPlay Receiver, which often
        // holds port 5000. Replace with your own laptop's local IP.
        const val DEFAULT_SERVER_BASE_URL = "http://192.168.1.100:5051"

        // Edited by hand in source, then the app rebuilt, for phones that need to reach the
        // server from outside the home WiFi (mobile data, a different WiFi network). Routed
        // through a Cloudflare Tunnel (cloudflared, running on the laptop) — no router
        // port-forwarding needed. HTTPS because Cloudflare terminates TLS at its edge; the
        // tunnel then forwards plain HTTP to localhost:5051 internally (see ~/.cloudflared/
        // config.yml). Auto-discovery is LAN broadcast only and can never reach this on its
        // own — this is the deliberate manual step a researcher takes once, in code, for a
        // remote deployment. Leave blank ("") to disable the remote fallback entirely.
        const val REMOTE_SERVER_URL = ""

        // Only needed if the Cloudflare Access application in front of REMOTE_SERVER_URL (§9)
        // requires a Service Token — the app has no browser to complete an interactive login,
        // so these headers stand in for that. Generate a token in Cloudflare Zero Trust
        // (Access → Service Auth), add a "Service Auth" policy allowing it on the Access
        // application, then paste both values here and rebuild. Leave both blank to send no
        // Access headers at all (e.g. when REMOTE_SERVER_URL isn't Access-protected).
        const val CF_ACCESS_CLIENT_ID = ""
        const val CF_ACCESS_CLIENT_SECRET = ""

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

    // Adds Cloudflare Access Service Token headers when configured (see CF_ACCESS_CLIENT_ID
    // above); a no-op builder step when they're blank, so this is safe to call unconditionally.
    private fun Request.Builder.withAccessHeaders(): Request.Builder {
        if (CF_ACCESS_CLIENT_ID.isNotEmpty()) header("CF-Access-Client-Id", CF_ACCESS_CLIENT_ID)
        if (CF_ACCESS_CLIENT_SECRET.isNotEmpty()) {
            header("CF-Access-Client-Secret", CF_ACCESS_CLIENT_SECRET)
        }
        return this
    }

    // Sends one low-resolution live-view frame. Used continuously while monitoring runs.
    fun uploadFrame(bytes: ByteArray): Boolean {
        for (base in candidateBaseUrls()) {
            try {
                val request = Request.Builder()
                    .url("$base/frame")
                    .header("X-Device-Id", deviceId)
                    .withAccessHeaders()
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
                    .withAccessHeaders()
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
                    .withAccessHeaders()
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        val body = response.body?.string() ?: return false
                        // A candidate can return 200 with a non-JSON body — e.g. an HTML login
                        // page from an auth gate (Cloudflare Access) sitting in front of it
                        // rather than the Flask server itself. Only trust this as "working" once
                        // the body actually parses, so a login page doesn't get cached as sticky.
                        val shouldStream = JSONObject(body).optBoolean("should_stream", false)
                        lastWorkingBaseUrl = base
                        return shouldStream
                    }
                }
            } catch (e: IOException) {
                // Try the next candidate base URL, if any.
            } catch (e: JSONException) {
                // Response wasn't JSON (e.g. an HTML auth page) — try the next candidate.
            }
        }
        return false
    }
}
