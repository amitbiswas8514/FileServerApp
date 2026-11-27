package com.fileserver.app

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

/**
 * Manages the cloudflared binary to create a Cloudflare Tunnel
 * that exposes the local HTTP server to the internet.
 *
 * Uses libcloudflared.so packaged in jniLibs/arm64-v8a.
 */
class CloudflareManager(
    private val context: Context,
    private val port: Int,
    private val onTunnelReady: (String) -> Unit
) {
    companion object {
        private const val TAG = "CloudflareManager"
        private val EXCLUDED_SUBDOMAINS = setOf(
            "api", "update", "pkg", "developers", "dash", "blog", 
            "www", "metrics", "edge", "cftunnel", "static", "login"
        )
        private val ANSI_REGEX = Regex("""\x1B\[[0-9;]*[a-zA-Z]""")
    }

    private var process: Process? = null
    private var tunnelUrl: String = ""
    private val recentLogs = mutableListOf<String>()

    var onStatusUpdate: ((String) -> Unit)? = null
    var onLogLine: ((String) -> Unit)? = null

    suspend fun start() = withContext(Dispatchers.IO) {
        try {
            onLogLine?.invoke("[INFO] Locating cloudflared binary...")
            val binary = getBinary()
            if (binary == null || !binary.exists()) {
                val err = "cloudflared binary not found in native library dir or files dir"
                Log.e(TAG, err)
                onLogLine?.invoke("[ERROR] $err")
                onStatusUpdate?.invoke("Error: binary missing")
                return@withContext
            }

            binary.setExecutable(true, false)
            onLogLine?.invoke("[INFO] Using binary: ${binary.absolutePath} (executable: ${binary.canExecute()})")

            // Ensure Android DNS configuration file exists for Go resolver
            ensureDnsConfig()

            // Ensure CA certificate bundle exists for SSL/TLS verification
            val caCertFile = ensureCaCertificates()
            if (caCertFile != null && caCertFile.exists()) {
                onLogLine?.invoke("[INFO] SSL CA bundle configured: ${caCertFile.name} (${caCertFile.length() / 1024} KB)")
            }

            onLogLine?.invoke("[CMD] Starting tunnel (HTTP/2 + IPv4) to http://127.0.0.1:$port ...")
            onStatusUpdate?.invoke("Connecting to Cloudflare edge...")

            // Use --protocol http2 and --edge-ip-version 4 to avoid UDP/QUIC drops and IPv6 loopback issues
            val pb = ProcessBuilder(
                binary.absolutePath,
                "tunnel",
                "--protocol", "http2",
                "--edge-ip-version", "4",
                "--url", "http://127.0.0.1:$port",
                "--no-autoupdate"
            ).apply {
                redirectErrorStream(true)
                environment()["HOME"] = context.filesDir.absolutePath
                environment()["TMPDIR"] = context.cacheDir.absolutePath
                environment()["GODEBUG"] = "netdns=go"
                if (caCertFile != null && caCertFile.exists()) {
                    environment()["SSL_CERT_FILE"] = caCertFile.absolutePath
                }
                environment()["SSL_CERT_DIR"] = "/system/etc/security/cacerts"
            }

            process = pb.start()
            onLogLine?.invoke("[INFO] cloudflared process spawned. Reading stream...")

            val reader = BufferedReader(InputStreamReader(process!!.inputStream))
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val raw = line ?: continue
                val clean = raw.replace(ANSI_REGEX, "").trim()
                if (clean.isEmpty()) continue

                Log.d(TAG, "cloudflared: $clean")
                synchronized(recentLogs) {
                    if (recentLogs.size > 100) recentLogs.removeAt(0)
                    recentLogs.add(clean)
                }
                onLogLine?.invoke(clean)

                // Check for real TryCloudflare quick tunnel URL
                val match = Regex("""https://([a-zA-Z0-9\-]+)\.trycloudflare\.com""", RegexOption.IGNORE_CASE).find(clean)
                if (match != null) {
                    val subdomain = match.groupValues[1].lowercase()
                    // Filter out internal API endpoints (e.g. api.trycloudflare.com)
                    if (subdomain !in EXCLUDED_SUBDOMAINS) {
                        tunnelUrl = match.value
                        Log.i(TAG, "Valid public tunnel URL detected: $tunnelUrl")
                        onLogLine?.invoke("⭐ Public Tunnel Ready: $tunnelUrl")
                        onTunnelReady(tunnelUrl)
                    }
                }

                // Also check for cfargotunnel.com
                val argoMatch = Regex("""https://([a-zA-Z0-9\-]+)\.cfargotunnel\.com""", RegexOption.IGNORE_CASE).find(clean)
                if (argoMatch != null && tunnelUrl.isEmpty()) {
                    val subdomain = argoMatch.groupValues[1].lowercase()
                    if (subdomain !in EXCLUDED_SUBDOMAINS) {
                        tunnelUrl = argoMatch.value
                        Log.i(TAG, "Valid argo tunnel URL detected: $tunnelUrl")
                        onLogLine?.invoke("⭐ Public Tunnel Ready: $tunnelUrl")
                        onTunnelReady(tunnelUrl)
                    }
                }

                if (process?.isAlive == false) {
                    val exitCode = process?.exitValue()
                    Log.w(TAG, "cloudflared process terminated with exit code: $exitCode")
                    onLogLine?.invoke("[EXIT] cloudflared exited with code $exitCode")
                    if (tunnelUrl.isEmpty()) {
                        onStatusUpdate?.invoke("Tunnel stopped (exit code $exitCode)")
                    }
                    break
                }
            }
        } catch (e: Exception) {
            val err = "Failed to run cloudflared: ${e.message}"
            Log.e(TAG, err, e)
            onLogLine?.invoke("[ERROR] $err")
            onStatusUpdate?.invoke("Error: ${e.message}")
        }
    }

    fun stop() {
        try {
            process?.destroy()
        } catch (e: Exception) {
            Log.e(TAG, "Error destroying process", e)
        }
        process = null
        tunnelUrl = ""
    }

    fun getTunnelUrl(): String = tunnelUrl

    fun getRecentLogs(): List<String> = synchronized(recentLogs) { recentLogs.toList() }

    private fun getBinary(): File? {
        // 1. Check native library directory (extracted when android:extractNativeLibs="true")
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val nativeLib = File(nativeDir, "libcloudflared.so")
        if (nativeLib.exists()) {
            return nativeLib
        }

        // 2. Check files directory
        val filesLib = File(context.filesDir, "libcloudflared.so")
        if (filesLib.exists()) {
            return filesLib
        }

        // 3. Fallback: check assets and copy
        try {
            val outFile = File(context.filesDir, "libcloudflared.so")
            context.assets.open("cloudflared").use { input ->
                outFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            outFile.setExecutable(true, false)
            return outFile
        } catch (e: Exception) {
            // Not in assets
        }

        return null
    }

    private fun ensureDnsConfig() {
        try {
            val content = "nameserver 1.1.1.1\nnameserver 8.8.8.8\nnameserver 1.0.0.1\nnameserver 8.8.4.4\noptions timeout:2 attempts:3\n"
            val targets = listOf(
                File("/sdcard/dns.conf"),
                File(android.os.Environment.getExternalStorageDirectory(), "dns.conf"),
                File(context.filesDir, "dns.conf")
            )
            for (f in targets) {
                try {
                    f.writeText(content)
                    f.setReadable(true, false)
                    Log.i(TAG, "DNS configuration written to: ${f.absolutePath}")
                } catch (e: Exception) {
                    Log.w(TAG, "Notice: could not write DNS to ${f.absolutePath}: ${e.message}")
                }
            }
            onLogLine?.invoke("[INFO] DNS configuration set (Cloudflare 1.1.1.1 + Google 8.8.8.8)")
        } catch (e: Exception) {
            Log.e(TAG, "ensureDnsConfig error", e)
        }
    }

    private fun ensureCaCertificates(): File? {
        val certFile = File(context.filesDir, "cacert.pem")
        try {
            if (!certFile.exists() || certFile.length() < 1000) {
                context.assets.open("cacert.pem").use { input ->
                    certFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
            certFile.setReadable(true, false)

            // Also replicate to external storage /sdcard/cacert.pem if possible
            try {
                val sdCert = File("/sdcard/cacert.pem")
                if (!sdCert.exists() || sdCert.length() != certFile.length()) {
                    certFile.copyTo(sdCert, overwrite = true)
                    sdCert.setReadable(true, false)
                }
            } catch (e: Exception) {
                // Secondary fallback ignored
            }

            return certFile
        } catch (e: Exception) {
            Log.e(TAG, "ensureCaCertificates error", e)
            onLogLine?.invoke("[WARN] Failed to unpack CA bundle: ${e.message}")
            return null
        }
    }
}
