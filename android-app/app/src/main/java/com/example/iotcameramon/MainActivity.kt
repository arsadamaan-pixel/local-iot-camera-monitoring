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
