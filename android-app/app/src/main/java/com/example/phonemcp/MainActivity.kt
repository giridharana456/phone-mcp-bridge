package com.example.phonemcp

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("phone_mcp_prefs", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val serverUrlInput = findViewById<EditText>(R.id.serverUrlInput)
        val tokenInput = findViewById<EditText>(R.id.tokenInput)
        val connectButton = findViewById<Button>(R.id.connectButton)
        val disconnectButton = findViewById<Button>(R.id.disconnectButton)
        val accessibilityButton = findViewById<Button>(R.id.accessibilityButton)
        val statusText = findViewById<TextView>(R.id.statusText)

        serverUrlInput.setText(prefs.getString("server_url", ""))
        tokenInput.setText(prefs.getString("device_token", ""))

        RelayClient.onStatusChange = { status ->
            runOnUiThread {
                val serviceState = if (PhoneControlService.instance != null) "ON" else "OFF"
                statusText.text = "Status: $status\nAccessibility Service: $serviceState"
            }
        }

        connectButton.setOnClickListener {
            val url = serverUrlInput.text.toString().trim()
            val token = tokenInput.text.toString().trim()
            if (url.isEmpty()) {
                statusText.text = "Status: Please enter a wss:// server URL"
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
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }

    override fun onResume() {
        super.onResume()
        val statusText = findViewById<TextView>(R.id.statusText)
        val serviceState = if (PhoneControlService.instance != null) "ON" else "OFF"
        statusText.text = "Status: ${RelayClient.currentStatus}\nAccessibility Service: $serviceState"
    }
}
