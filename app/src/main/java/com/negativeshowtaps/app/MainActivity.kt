package com.negativeshowtaps.app

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.snackbar.Snackbar
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var tvOverlayStatus: TextView
    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var tvProjectionStatus: TextView

    private lateinit var btnGrantOverlay: MaterialButton
    private lateinit var btnGrantAccessibility: MaterialButton
    private lateinit var btnGrantProjection: MaterialButton

    private lateinit var switchMaster: MaterialSwitch
    private lateinit var switchHighContrast: MaterialSwitch
    private lateinit var sliderRadius: Slider
    private lateinit var sliderAlpha: Slider
    private lateinit var tvRadiusValue: TextView
    private lateinit var tvAlphaValue: TextView

    private lateinit var projectionManager: MediaProjectionManager
    private var suppressMasterListener = false

    private val overlaySettingsLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshPermissionStates()
        }

    private val accessibilitySettingsLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshPermissionStates()
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                launchMediaProjectionPrompt()
            } else {
                showMessage(getString(R.string.msg_notification_required))
            }
        }

    private val mediaProjectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                val serviceIntent = Intent(this, TouchOverlayService::class.java).apply {
                    action = TouchOverlayService.ACTION_START_PROJECTION
                    putExtra(TouchOverlayService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(TouchOverlayService.EXTRA_RESULT_DATA, result.data)
                }
                ContextCompat.startForegroundService(this, serviceIntent)
                showMessage(getString(R.string.msg_projection_active))
            } else {
                showMessage(getString(R.string.msg_projection_denied))
            }
            refreshPermissionStates()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        bindViews()
        restoreSavedControls()
        setupListeners()
        refreshPermissionStates()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStates()
    }

    private fun bindViews() {
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        tvProjectionStatus = findViewById(R.id.tvProjectionStatus)

        btnGrantOverlay = findViewById(R.id.btnGrantOverlay)
        btnGrantAccessibility = findViewById(R.id.btnGrantAccessibility)
        btnGrantProjection = findViewById(R.id.btnGrantProjection)

        switchMaster = findViewById(R.id.switchMaster)
        switchHighContrast = findViewById(R.id.switchHighContrast)
        sliderRadius = findViewById(R.id.sliderRadius)
        sliderAlpha = findViewById(R.id.sliderAlpha)
        tvRadiusValue = findViewById(R.id.tvRadiusValue)
        tvAlphaValue = findViewById(R.id.tvAlphaValue)
    }

    private fun restoreSavedControls() {
        suppressMasterListener = true
        switchMaster.isChecked = OverlayPreferences.isServiceEnabled(this)
        suppressMasterListener = false

        val highContrast = OverlayPreferences.isHighContrastMode(this)
        switchHighContrast.isChecked = highContrast

        val radiusDp = OverlayPreferences.getRadiusDp(this)
        sliderRadius.value = radiusDp.coerceIn(sliderRadius.valueFrom, sliderRadius.valueTo)
        tvRadiusValue.text = getString(R.string.format_dp, radiusDp.roundToInt())

        val alphaPercent = OverlayPreferences.getAlphaPercent(this)
        sliderAlpha.value = alphaPercent.toFloat().coerceIn(sliderAlpha.valueFrom, sliderAlpha.valueTo)
        tvAlphaValue.text = getString(R.string.format_percent, alphaPercent)
    }

    private fun setupListeners() {
        btnGrantOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlaySettingsLauncher.launch(intent)
        }

        btnGrantAccessibility.setOnClickListener {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            accessibilitySettingsLauncher.launch(intent)
        }

        btnGrantProjection.setOnClickListener {
            requestScreenCaptureWithNotificationCheck()
        }

        switchMaster.setOnCheckedChangeListener { _, isChecked ->
            if (suppressMasterListener) return@setOnCheckedChangeListener

            if (isChecked) {
                if (!hasOverlayPermission() || !isAccessibilityEnabled()) {
                    suppressMasterListener = true
                    switchMaster.isChecked = false
                    suppressMasterListener = false
                    showMessage(getString(R.string.msg_permissions_incomplete))
                    return@setOnCheckedChangeListener
                }
                if (!OverlayPreferences.isHighContrastMode(this) &&
                    !TouchOverlayService.hasActiveMediaProjection()
                ) {
                    showMessage(getString(R.string.msg_prompt_projection_needed))
                    requestScreenCaptureWithNotificationCheck()
                }
            }

            OverlayPreferences.setServiceEnabled(this, isChecked)
            notifyServiceConfigChanged()
        }

        switchHighContrast.setOnCheckedChangeListener { _, isChecked ->
            OverlayPreferences.setHighContrastMode(this, isChecked)
            if (isChecked && TouchOverlayService.hasActiveMediaProjection()) {
                val stopIntent = Intent(this, TouchOverlayService::class.java).apply {
                    action = TouchOverlayService.ACTION_STOP_PROJECTION
                }
                startService(stopIntent)
            }
            notifyServiceConfigChanged()
            refreshPermissionStates()
        }

        sliderRadius.addOnChangeListener { _, value, _ ->
            tvRadiusValue.text = getString(R.string.format_dp, value.roundToInt())
            OverlayPreferences.setRadiusDp(this, value)
            notifyServiceConfigChanged()
        }

        sliderAlpha.addOnChangeListener { _, value, _ ->
            val alphaInt = value.roundToInt()
            tvAlphaValue.text = getString(R.string.format_percent, alphaInt)
            OverlayPreferences.setAlphaPercent(this, alphaInt)
            notifyServiceConfigChanged()
        }
    }

    private fun requestScreenCaptureWithNotificationCheck() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        launchMediaProjectionPrompt()
    }

    private fun launchMediaProjectionPrompt() {
        mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun notifyServiceConfigChanged() {
        if (TouchOverlayService.isAccessibilityServiceRunning()) {
            val intent = Intent(this, TouchOverlayService::class.java).apply {
                action = TouchOverlayService.ACTION_REFRESH_CONFIG
            }
            startService(intent)
        }
    }

    private fun refreshPermissionStates() {
        val overlayGranted = hasOverlayPermission()
        val accessibilityGranted = isAccessibilityEnabled()
        val projectionGranted = TouchOverlayService.hasActiveMediaProjection()
        val highContrast = OverlayPreferences.isHighContrastMode(this)

        tvOverlayStatus.text = if (overlayGranted) {
            getString(R.string.status_granted)
        } else {
            getString(R.string.status_required)
        }
        tvOverlayStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (overlayGranted) R.color.status_granted else R.color.status_pending
            )
        )
        btnGrantOverlay.isEnabled = !overlayGranted

        tvAccessibilityStatus.text = if (accessibilityGranted) {
            getString(R.string.status_granted)
        } else {
            getString(R.string.status_required)
        }
        tvAccessibilityStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (accessibilityGranted) R.color.status_granted else R.color.status_pending
            )
        )
        btnGrantAccessibility.text = if (accessibilityGranted) {
            getString(R.string.btn_manage)
        } else {
            getString(R.string.btn_enable)
        }

        tvProjectionStatus.text = when {
            highContrast -> getString(R.string.status_bypassed_battery)
            projectionGranted -> getString(R.string.status_active)
            else -> getString(R.string.status_not_active)
        }
        tvProjectionStatus.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    highContrast -> R.color.status_neutral
                    projectionGranted -> R.color.status_granted
                    else -> R.color.status_pending
                }
            )
        )
        btnGrantProjection.isEnabled = !highContrast
    }

    private fun hasOverlayPermission(): Boolean = Settings.canDrawOverlays(this)

    private fun isAccessibilityEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledServices = am.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        )
        val expectedComponent = ComponentName(this, TouchOverlayService::class.java)
        return enabledServices.any { info ->
            val serviceInfo = info.resolveInfo.serviceInfo
            ComponentName(serviceInfo.packageName, serviceInfo.name) == expectedComponent
        }
    }

    private fun showMessage(message: String) {
        Snackbar.make(findViewById(android.R.id.content), message, Snackbar.LENGTH_SHORT).show()
    }
}
