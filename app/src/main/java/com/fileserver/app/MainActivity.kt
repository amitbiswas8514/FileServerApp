package com.fileserver.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.IBinder
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.fileserver.app.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var serverService: FileServerService? = null
    private var isBound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as FileServerService.LocalBinder
            serverService = localBinder.getService()
            isBound = true
            updateUi()
            loadLogs()
            serverService?.statusCallback = { running, lanUrl, cloudUrl ->
                runOnUiThread { refreshStatus(running, lanUrl, cloudUrl) }
            }
            serverService?.logCallback = { line ->
                runOnUiThread { appendLog(line) }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            serverService = null
        }
    }

    // --- Permission launchers ---
    private val manageStorageLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            checkAndStartServer()
        }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            if (results.values.all { it }) {
                startServerService()
            } else {
                Toast.makeText(this, "Storage permissions are required to browse files.", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Bind to service
        Intent(this, FileServerService::class.java).also { intent ->
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }

        binding.btnToggleServer.setOnClickListener {
            if (serverService?.isRunning() == true) {
                stopServerService()
            } else {
                checkAndStartServer()
            }
        }

        binding.btnCopyLan.setOnClickListener {
            copyToClipboard(binding.tvLanUrl.text.toString())
        }

        binding.btnCopyCloud.setOnClickListener {
            copyToClipboard(binding.tvCloudUrl.text.toString())
        }

        binding.btnToggleAllIps.setOnClickListener {
            val isVisible = binding.llAllAddresses.visibility == View.VISIBLE
            binding.llAllAddresses.visibility = if (isVisible) View.GONE else View.VISIBLE
            binding.tvAllIpsArrow.text = if (isVisible) "▼" else "▲"
        }

        binding.btnOpenBrowser.setOnClickListener {
            val url = binding.tvLanUrl.text.toString()
            if (url.startsWith("http")) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
        }

        binding.switchCloudflare.setOnCheckedChangeListener { _, isChecked ->
            serverService?.enableCloudflare(isChecked)
            binding.cloudSection.visibility = if (isChecked) View.VISIBLE else View.GONE
            if (isChecked) {
                binding.tvCloudUrl.text = "Starting Cloudflare tunnel..."
            }
        }

        // Setup PIN Protection settings
        val prefs = getSharedPreferences("fileserver_prefs", Context.MODE_PRIVATE)
        val pinEnabled = prefs.getBoolean("pin_enabled", false)
        val currentPin = prefs.getString("pin_code", "") ?: ""

        binding.switchPin.isChecked = pinEnabled
        binding.pinSettingsContainer.visibility = if (pinEnabled) View.VISIBLE else View.GONE
        updatePinDisplay(currentPin)

        binding.switchPin.setOnCheckedChangeListener { _, isChecked ->
            val p = prefs.getString("pin_code", "") ?: ""
            if (isChecked && p.isEmpty()) {
                showSetPinDialog { newPin ->
                    if (newPin.isNotEmpty()) {
                        prefs.edit().putBoolean("pin_enabled", true).putString("pin_code", newPin).apply()
                        binding.pinSettingsContainer.visibility = View.VISIBLE
                        updatePinDisplay(newPin)
                        serverService?.updatePinSettings(true, newPin)
                    } else {
                        binding.switchPin.isChecked = false
                    }
                }
            } else {
                prefs.edit().putBoolean("pin_enabled", isChecked).apply()
                binding.pinSettingsContainer.visibility = if (isChecked) View.VISIBLE else View.GONE
                serverService?.updatePinSettings(isChecked, p)
            }
        }

        binding.btnSetPin.setOnClickListener {
            showSetPinDialog { newPin ->
                if (newPin.isNotEmpty()) {
                    prefs.edit().putBoolean("pin_enabled", true).putString("pin_code", newPin).apply()
                    binding.switchPin.isChecked = true
                    binding.pinSettingsContainer.visibility = View.VISIBLE
                    updatePinDisplay(newPin)
                    serverService?.updatePinSettings(true, newPin)
                }
            }
        }

        binding.btnClearLogs.setOnClickListener {
            serverService?.clearLogs()
            binding.tvConsoleLogs.text = ""
        }

        binding.btnCopyLogs.setOnClickListener {
            copyToClipboard(binding.tvConsoleLogs.text.toString())
        }
    }

    override fun onResume() {
        super.onResume()
        updateUi()
        loadLogs()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
    }

    private fun checkAndStartServer() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                AlertDialog.Builder(this)
                    .setTitle("All Files Access Required")
                    .setMessage("This app needs 'All Files Access' permission to serve your files. Please grant it in the next screen.")
                    .setPositiveButton("Grant") { _, _ ->
                        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:$packageName"))
                        manageStorageLauncher.launch(intent)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
                return
            }
        } else {
            val needed = mutableListOf<String>()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
            if (needed.isNotEmpty()) {
                permissionLauncher.launch(needed.toTypedArray())
                return
            }
        }
        startServerService()
    }

    private fun startServerService() {
        val intent = Intent(this, FileServerService::class.java).apply {
            action = FileServerService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        // Rebind to get callbacks
        bindService(Intent(this, FileServerService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun stopServerService() {
        val intent = Intent(this, FileServerService::class.java).apply {
            action = FileServerService.ACTION_STOP
        }
        startService(intent)
        updateUi()
    }

    private fun updateUi() {
        val running = serverService?.isRunning() ?: false
        val lan = serverService?.getLanUrl() ?: ""
        val cloud = serverService?.getCloudUrl() ?: ""
        refreshStatus(running, lan, cloud)
    }

    private fun refreshStatus(running: Boolean, lanUrl: String, cloudUrl: String) {
        binding.btnToggleServer.text = if (running) "⏹ Stop Server" else "▶ Start Server"
        binding.statusIndicator.setBackgroundResource(
            if (running) R.drawable.indicator_green else R.drawable.indicator_red
        )
        binding.tvStatus.text = if (running) "Server Running" else "Server Stopped"

        binding.serverInfoCard.visibility = if (running) View.VISIBLE else View.GONE
        binding.tvLanUrl.text = lanUrl.ifEmpty { "Detecting..." }

        if (cloudUrl.startsWith("http")) {
            binding.tvCloudUrl.text = cloudUrl
            binding.tvCloudUrl.setTextColor(android.graphics.Color.parseColor("#059669"))
            binding.btnCopyCloud.visibility = View.VISIBLE
            binding.cloudSection.visibility = View.VISIBLE
            binding.switchCloudflare.isChecked = true
        } else if (cloudUrl.isNotEmpty()) {
            binding.tvCloudUrl.text = cloudUrl
            binding.tvCloudUrl.setTextColor(android.graphics.Color.parseColor("#D97706"))
            binding.btnCopyCloud.visibility = View.GONE
            binding.cloudSection.visibility = View.VISIBLE
        } else if (binding.switchCloudflare.isChecked) {
            binding.tvCloudUrl.text = "Starting tunnel..."
            binding.tvCloudUrl.setTextColor(android.graphics.Color.parseColor("#D97706"))
            binding.btnCopyCloud.visibility = View.GONE
        }

        // Populate all available network IP addresses (IPv4 and IPv6)
        binding.llAllAddresses.removeAllViews()
        val addrs = serverService?.getAllNetworkAddresses() ?: emptyList()
        if (addrs.isEmpty()) {
            val tv = android.widget.TextView(this).apply {
                text = "No network interfaces detected."
                setTextColor(android.graphics.Color.parseColor("#94A3B8"))
                textSize = 12f
            }
            binding.llAllAddresses.addView(tv)
        } else {
            for (addr in addrs) {
                val row = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, (4 * resources.displayMetrics.density).toInt(), 0, (4 * resources.displayMetrics.density).toInt())
                }
                val infoCol = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val tvLabel = android.widget.TextView(this).apply {
                    text = addr.label
                    textSize = 11f
                    setTextColor(android.graphics.Color.parseColor("#64748B"))
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                }
                val tvUrl = android.widget.TextView(this).apply {
                    text = addr.url
                    textSize = 13f
                    setTextColor(if (addr.isIpv6) android.graphics.Color.parseColor("#7C3AED") else android.graphics.Color.parseColor("#2563EB"))
                    typeface = android.graphics.Typeface.MONOSPACE
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                }
                infoCol.addView(tvLabel)
                infoCol.addView(tvUrl)

                val btnCopy = android.widget.Button(this, null, androidx.appcompat.R.attr.buttonStyleSmall).apply {
                    text = "Copy"
                    textSize = 11f
                    backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#F1F5F9"))
                    setTextColor(android.graphics.Color.parseColor("#1E293B"))
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        (32 * resources.displayMetrics.density).toInt()
                    ).apply {
                        marginStart = (6 * resources.displayMetrics.density).toInt()
                    }
                    setOnClickListener { copyToClipboard(addr.url) }
                }

                row.addView(infoCol)
                row.addView(btnCopy)
                binding.llAllAddresses.addView(row)
            }
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clip = android.content.ClipData.newPlainText("URL", text)
        clipboard.setPrimaryClip(clip)
        Toast.makeText(this, "Copied!", Toast.LENGTH_SHORT).show()
    }

    private fun loadLogs() {
        val logs = serverService?.getLogs() ?: emptyList()
        if (logs.isNotEmpty()) {
            binding.tvConsoleLogs.text = logs.joinToString("\n")
            scrollToBottom()
        }
    }

    private fun appendLog(line: String) {
        val current = binding.tvConsoleLogs.text.toString()
        if (current.startsWith("Logs will appear here") || current.startsWith("Ready")) {
            binding.tvConsoleLogs.text = line
        } else {
            binding.tvConsoleLogs.append("\n$line")
        }
        scrollToBottom()
    }

    private fun scrollToBottom() {
        binding.scrollLogs.post {
            binding.scrollLogs.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun updatePinDisplay(pin: String) {
        if (pin.isEmpty()) {
            binding.tvPinStatus.text = "PIN: Not configured"
        } else {
            binding.tvPinStatus.text = "Active PIN: " + "•".repeat(pin.length)
        }
    }

    private fun showSetPinDialog(onPinSet: (String) -> Unit) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "Enter 4-8 digit PIN"
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }

        AlertDialog.Builder(this)
            .setTitle("🔒 Set Webpage PIN")
            .setMessage("Enter a numeric PIN code required to open your files in the browser:")
            .setView(input)
            .setPositiveButton("Save PIN") { _, _ ->
                val pin = input.text.toString().trim()
                if (pin.length < 4) {
                    Toast.makeText(this, "PIN must be at least 4 digits", Toast.LENGTH_SHORT).show()
                    onPinSet("")
                } else {
                    Toast.makeText(this, "PIN configured successfully!", Toast.LENGTH_SHORT).show()
                    onPinSet(pin)
                }
            }
            .setNegativeButton("Cancel") { _, _ ->
                onPinSet("")
            }
            .show()
    }
}
