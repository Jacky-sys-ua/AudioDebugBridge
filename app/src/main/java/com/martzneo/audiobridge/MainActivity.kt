package com.martzneo.audiobridge

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var cbMixMic: CheckBox
    private lateinit var btnAccessibility: Button
    private lateinit var btnStartBridge: Button
    private lateinit var btnStopBridge: Button

    private val projectionManager: MediaProjectionManager by lazy {
        getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        launchScreenCapturePrompt()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            val serviceIntent = Intent(this, AudioBridgeService::class.java).apply {
                putExtra(AudioBridgeService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(AudioBridgeService.EXTRA_DATA, data)
                putExtra(AudioBridgeService.EXTRA_MIX_MIC, cbMixMic.isChecked)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            tvStatus.text = "ACTIVE (Port ${AudioBridgeService.PORT} Ready)"
        } else {
            tvStatus.text = "Permission cancelled — tap Start Audio Bridge and select Start now"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        cbMixMic = findViewById(R.id.cbMixMic)
        btnAccessibility = findViewById(R.id.btnAccessibility)
        btnStartBridge = findViewById(R.id.btnStartBridge)
        btnStopBridge = findViewById(R.id.btnStopBridge)

        btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnStartBridge.setOnClickListener {
            requestRequiredPermissionsAndStart()
        }

        btnStopBridge.setOnClickListener {
            val stopIntent = Intent(this, AudioBridgeService::class.java).apply {
                action = AudioBridgeService.ACTION_STOP
            }
            ContextCompat.startForegroundService(this, stopIntent)
            tvStatus.text = "STOPPED"
        }
    }

    private fun requestRequiredPermissionsAndStart() {
        val needed = mutableListOf<String>()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            launchScreenCapturePrompt()
        }
    }

    private fun launchScreenCapturePrompt() {
        screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent())
    }
}
