package com.example.phonemcp

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat

class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("phone_mcp_prefs", Context.MODE_PRIVATE) }

    private fun serviceEnabled(): Boolean {
        if (PhoneControlService.instance != null) return true
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        return enabled.split(':').any { it.equals("$packageName/${PhoneControlService::class.java.name}", true) }
    }

    /**
     * Auto-enables the accessibility service when WRITE_SECURE_SETTINGS was granted over ADB
     * (`adb shell pm grant com.example.phonemcp android.permission.WRITE_SECURE_SETTINGS`).
     * Returns false when Android refuses (the normal case without ADB), so the caller opens the settings screen.
     */
    private fun autoEnableAccessibility(): Boolean {
        val mine = "$packageName/${PhoneControlService::class.java.name}"
        val current = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        if (current.split(':').any { it.equals(mine, true) }) return true
        return try {
            val updated = if (current.isBlank()) mine else "$current:$mine"
            Settings.Secure.putString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
            Settings.Secure.putString(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, "1")
            true
        } catch (_: SecurityException) {
            false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // MuseDive palette switch (Paper / Violet), applied before the layout is inflated.
        setTheme(if (prefs.getString("theme", "paper") == "violet") R.style.Theme_PhoneMcp_Violet else R.style.Theme_PhoneMcp)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val themeButton = findViewById<TextView>(R.id.themeButton)
        themeButton.text = getString(if (prefs.getString("theme", "paper") == "violet") R.string.theme_violet else R.string.theme_paper)
        themeButton.setOnClickListener {
            prefs.edit().putString("theme", if (prefs.getString("theme", "paper") == "violet") "paper" else "violet").apply()
            recreate()
        }

        val serverUrlInput = findViewById<EditText>(R.id.serverUrlInput)
        val tokenInput = findViewById<EditText>(R.id.tokenInput)
        val connectButton = findViewById<Button>(R.id.connectButton)
        val disconnectButton = findViewById<Button>(R.id.disconnectButton)
        val accessibilityButton = findViewById<Button>(R.id.accessibilityButton)
        val bubbleSwitch = findViewById<Switch>(R.id.bubbleSwitch)
        val stopOnLockSwitch = findViewById<Switch>(R.id.stopOnLockSwitch)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
        }

        serverUrlInput.setText(prefs.getString("server_url", ""))
        tokenInput.setText(prefs.getString("device_token", ""))
        bubbleSwitch.isChecked = prefs.getBoolean("show_bubble", true)
        stopOnLockSwitch.isChecked = prefs.getBoolean("stop_on_lock", true)

        bubbleSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("show_bubble", checked).apply()
            PhoneControlService.instance?.refreshBubble()
        }
        stopOnLockSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("stop_on_lock", checked).apply()
            if (!checked) ApprovalGate.cancelAll()
        }

        RelayClient.onStatusChange = { status ->
            runOnUiThread { renderStatus(status) }
        }

        connectButton.setOnClickListener {
            val url = serverUrlInput.text.toString().trim()
            val token = tokenInput.text.toString().trim()
            if (url.isEmpty()) {
                findViewById<TextView>(R.id.statusText).text = "Status: Please enter a wss:// server URL"
                return@setOnClickListener
            }
            prefs.edit()
                .putString("server_url", url)
                .putString("device_token", token)
                .apply()

            RelayClient.connect(url, token)
        }

        disconnectButton.setOnClickListener {
            RelayClient.disconnect()
        }

        accessibilityButton.setOnClickListener {
            if (!autoEnableAccessibility()) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } else {
                renderStatus(RelayClient.currentStatus)
            }
        }
    }

    private fun renderStatus(status: String) {
        val statusText = findViewById<TextView>(R.id.statusText)
        val chip = findViewById<TextView>(R.id.statusChip)
        val serviceOn = serviceEnabled()
        val busy = PhoneControlService.instance?.busy == true
        val dots = if (busy) " (working...)" else ""
        val trusted = if (ActionGuard.isTrusted) "\nAllow all: on for this task" else ""
        chip.text = "$status$dots · ${if (busy) "Working" else if (serviceOn) "Accessibility on" else "Accessibility off"}"
        val chipColor = when {
            status == "Connected" && serviceOn && !busy -> getColor(R.color.ok_green)
            status == "Connected" || busy -> getColor(R.color.warn_amber)
            else -> getColor(R.color.stop_red)
        }
        chip.setTextColor(chipColor)
        var text = "Status: $status$dots\nAccessibility Service: ${if (serviceOn) "ON" else "OFF"}$trusted"
        if (!serviceOn) {
            val canAuto = try {
                checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED
            } catch (_: Exception) {
                false
            }
            text += if (canAuto) "\nTap the button to switch the service on automatically."
            else "\nTo auto-enable, run once over USB:\n adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"
        }
        statusText.text = text
    }

    override fun onResume() {
        super.onResume()
        renderStatus(RelayClient.currentStatus)
        PhoneControlService.instance?.refreshBubble()
    }
}
