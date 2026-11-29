package com.fileserver.app

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class FileHttpServer(private val myPort: Int, private val context: Context) : NanoHTTPD(myPort) {

    companion object {
        private const val TAG = "FileHttpServer"
        private const val TOKEN_COOKIE = "fileserver_token"
    }

    // PIN Protection state (configured by service / user settings)
    var isPinEnabled: Boolean = false
    var pinCode: String = ""
    var addressProvider: (() -> List<NetworkAddress>)? = null

    // In-memory valid session tokens
    private val activeSessions = ConcurrentHashMap.newKeySet<String>()

    private fun isSessionValid(session: IHTTPSession): Boolean {
        if (!isPinEnabled || pinCode.isEmpty()) return true

        // 1. Check Cookie
        val cookies = session.cookies
        val cookieToken = cookies.read(TOKEN_COOKIE)
        if (!cookieToken.isNullOrEmpty() && activeSessions.contains(cookieToken)) {
            return true
        }

        // 2. Check X-Auth-Token header
        val headerToken = session.headers["x-auth-token"] ?: session.headers["X-Auth-Token"]
        if (!headerToken.isNullOrEmpty() && activeSessions.contains(headerToken)) {
            return true
        }

        // 3. Check query param 'token' (for media src tags: <img>, <video>, <audio>, <a> download)
        val paramToken = session.parameters["token"]?.firstOrNull()
        if (!paramToken.isNullOrEmpty() && activeSessions.contains(paramToken)) {
            return true
        }

        return false
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        val method = session.method
        Log.d(TAG, "$method $uri")

        return try {
            // Handle CORS preflight
            if (method == Method.OPTIONS) {
                return corsResponse(Response.Status.OK, MIME_PLAINTEXT, "").apply {
                    addHeader("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS")
                    addHeader("Access-Control-Allow-Headers", "Content-Type, X-Auth-Token, Authorization")
                }
            }

            // Public endpoints that do not require authentication
            when {
                uri == "/" || uri == "/index.html" -> serveHtml()
                uri == "/favicon.ico" -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "")

                // Auth status check
                uri == "/api/auth/status" -> {
                    val authenticated = isSessionValid(session)
                    val json = JSONObject().apply {
                        put("pinRequired", isPinEnabled && pinCode.isNotEmpty())
                        put("authenticated", authenticated)
                        put("developer", "Amit (@decode_with_amit)")
                    }
                    corsResponse(Response.Status.OK, "application/json", json.toString())
                }

                // Auth login (verify PIN)
                uri == "/api/auth/login" && method == Method.POST -> handleLogin(session)

                // Auth logout
                uri == "/api/auth/logout" && method == Method.POST -> handleLogout(session)

                // Protected APIs: verify PIN session
                else -> {
                    if (isPinEnabled && pinCode.isNotEmpty() && !isSessionValid(session)) {
                        val err = JSONObject().apply {
                            put("error", "Unauthorized. PIN protection is enabled.")
                            put("pinRequired", true)
                        }
                        corsResponse(Response.Status.UNAUTHORIZED, "application/json", err.toString())
                    } else {
                        routeProtectedApi(session, uri, method)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling request: ${e.message}", e)
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Error: ${e.message}")
        }
    }

    private fun handleLogin(session: IHTTPSession): Response {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val postData = files["postData"] ?: ""
        var submittedPin = session.parameters["pin"]?.firstOrNull() ?: ""

        if (submittedPin.isEmpty() && postData.isNotEmpty()) {
            try {
                val json = JSONObject(postData)
                submittedPin = json.optString("pin", "")
            } catch (e: Exception) {
                // Not JSON, raw body fallback
                submittedPin = postData.trim()
            }
        }

        if (submittedPin == pinCode) {
            val token = UUID.randomUUID().toString()
            activeSessions.add(token)
            val json = JSONObject().apply {
                put("success", true)
                put("token", token)
                put("message", "PIN verified successfully")
            }
            val res = corsResponse(Response.Status.OK, "application/json", json.toString())
            res.addHeader("Set-Cookie", "$TOKEN_COOKIE=$token; Path=/; Max-Age=86400; SameSite=Lax")
            return res
        } else {
            val json = JSONObject().apply {
                put("success", false)
                put("error", "Incorrect PIN. Please try again.")
            }
            return corsResponse(Response.Status.UNAUTHORIZED, "application/json", json.toString())
        }
    }

    private fun handleLogout(session: IHTTPSession): Response {
        val cookieToken = session.cookies.read(TOKEN_COOKIE)
        if (!cookieToken.isNullOrEmpty()) {
            activeSessions.remove(cookieToken)
        }
        val headerToken = session.headers["x-auth-token"] ?: session.headers["X-Auth-Token"]
        if (!headerToken.isNullOrEmpty()) {
            activeSessions.remove(headerToken)
        }
        val json = JSONObject().apply {
            put("success", true)
            put("message", "Logged out")
        }
        val res = corsResponse(Response.Status.OK, "application/json", json.toString())
        res.addHeader("Set-Cookie", "$TOKEN_COOKIE=; Path=/; Max-Age=0; SameSite=Lax")
        return res
    }

    private fun routeProtectedApi(session: IHTTPSession, uri: String, method: Method): Response {
        return when {
            // --- API: device and storage info ---
            uri.startsWith("/api/info") -> serveInfo()

            // --- API: list directory ---
            uri.startsWith("/api/list") -> {
                val path = session.parameters["path"]?.firstOrNull() ?: ""
                serveDirectoryListing(path)
            }

            // --- API: create folder ---
            uri.startsWith("/api/mkdir") -> handleMkdir(session)

            // --- API: rename file/folder ---
            uri.startsWith("/api/rename") -> handleRename(session)

            // --- API: download / stream file ---
            uri.startsWith("/api/download") -> {
                val path = session.parameters["path"]?.firstOrNull() ?: ""
                serveFile(session, path)
            }

            // --- API: download as zip ---
            uri.startsWith("/api/zip") -> handleZipDownload(session)

            // --- API: upload file ---
            uri.startsWith("/api/upload") && method == Method.POST -> {
                handleUpload(session)
            }

            // --- API: delete file / folder ---
            uri.startsWith("/api/delete") && method == Method.DELETE -> {
                val path = session.parameters["path"]?.firstOrNull() ?: ""
                deleteFile(path)
            }

            // --- Catch-all ---
            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
        }
    }

    // ---- Serve device and storage info ----
    private fun serveInfo(): Response {
        val base = Environment.getExternalStorageDirectory()
        val stat = StatFs(base.path)
        val freeBytes = stat.availableBytes
        val totalBytes = stat.totalBytes
        val device = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
        val addrs = addressProvider?.invoke() ?: emptyList()
        val addrsArray = JSONArray()
        addrs.forEach { a ->
            addrsArray.put(JSONObject().apply {
                put("ip", a.ip)
                put("isIpv6", a.isIpv6)
                put("label", a.label)
                put("url", a.url)
                put("iface", a.interfaceName)
            })
        }
        val json = JSONObject().apply {
            put("device", device)
            put("freeBytes", freeBytes)
            put("totalBytes", totalBytes)
            put("port", myPort)
            put("addresses", addrsArray)
        }
        return corsResponse(Response.Status.OK, "application/json", json.toString())
    }

    // ---- Serve the single-page HTML UI from assets ----
    private fun serveHtml(): Response {
        val html = try {
            context.assets.open("web/index.html").bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            "<h1>File Server</h1><p>Error loading web UI: ${e.message}</p>"
        }
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
    }

    // ---- Directory listing as JSON ----
    private fun serveDirectoryListing(relativePath: String): Response {
        val base = Environment.getExternalStorageDirectory()
        val target = if (relativePath.isEmpty()) base else File(base, sanitizePath(relativePath))

        if (!target.exists() || !target.isDirectory) {
            return jsonError("Not a directory: $relativePath")
        }

        val files = target.listFiles() ?: emptyArray()
        val arr = JSONArray()
        files.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })).forEach { f ->
            arr.put(JSONObject().apply {
                put("name", f.name)
                put("path", f.relativeTo(base).path.replace("\\", "/"))
                put("isDir", f.isDirectory)
                put("size", if (f.isFile) f.length() else 0)
                put("modified", f.lastModified())
                put("mimeType", if (f.isFile) getMimeType(f.name) else "")
            })
        }

        return corsResponse(Response.Status.OK, "application/json", arr.toString())
    }

    // ---- Create directory ----
    private fun handleMkdir(session: IHTTPSession): Response {
        val path = session.parameters["path"]?.firstOrNull() ?: ""
        val name = session.parameters["name"]?.firstOrNull() ?: ""
        if (name.isBlank()) return jsonError("Folder name cannot be empty")
        val base = Environment.getExternalStorageDirectory()
        val parent = if (path.isEmpty()) base else File(base, sanitizePath(path))
        val newDir = File(parent, sanitizePath(name))
        val created = newDir.mkdirs() || newDir.exists()
        val json = JSONObject().apply { put("success", created) }
        return corsResponse(Response.Status.OK, "application/json", json.toString())
    }

    // ---- Rename file or directory ----
    private fun handleRename(session: IHTTPSession): Response {
        val path = session.parameters["path"]?.firstOrNull() ?: ""
        val newName = session.parameters["newName"]?.firstOrNull() ?: ""
        if (path.isBlank() || newName.isBlank()) return jsonError("Invalid parameters")
        val base = Environment.getExternalStorageDirectory()
        val file = File(base, sanitizePath(path))
        val target = File(file.parentFile, sanitizePath(newName))
        val renamed = file.renameTo(target)
        val json = JSONObject().apply { put("success", renamed) }
        return corsResponse(Response.Status.OK, "application/json", json.toString())
    }

    // ---- Stream a file for download/view with HTTP 206 Partial Content (Range) support ----
    private fun serveFile(session: IHTTPSession, relativePath: String): Response {
        val base = Environment.getExternalStorageDirectory()
        val file = File(base, sanitizePath(relativePath))

        if (!file.exists() || !file.isFile) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "File not found")
        }

        val fileLength = file.length()
        val mime = getMimeType(file.name)
        val rangeHeader = session.headers["range"] ?: session.headers["Range"]

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            var startFrom: Long = 0
            var endAt: Long = fileLength - 1
            val rangeValue = rangeHeader.substring(6).trim()
            val minusPos = rangeValue.indexOf('-')
            if (minusPos > 0) {
                try {
                    startFrom = rangeValue.substring(0, minusPos).toLong()
                    val endPart = rangeValue.substring(minusPos + 1).trim()
                    if (endPart.isNotEmpty()) {
                        endAt = endPart.toLong()
                    }
                } catch (e: NumberFormatException) {}
            } else if (minusPos == 0) {
                try {
                    val count = rangeValue.substring(1).toLong()
                    startFrom = fileLength - count
                } catch (e: NumberFormatException) {}
            }

            if (startFrom >= fileLength) {
                val res = newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "")
                res.addHeader("Content-Range", "bytes */$fileLength")
                res.addHeader("Access-Control-Allow-Origin", "*")
                return res
            }

            if (endAt >= fileLength) {
                endAt = fileLength - 1
            }

            val contentLength = endAt - startFrom + 1
            val fis = FileInputStream(file).apply { skip(startFrom) }

            val response = newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, mime, fis, contentLength)
            response.addHeader("Content-Disposition", "inline; filename=\"${file.name}\"")
            response.addHeader("Accept-Ranges", "bytes")
            response.addHeader("Content-Range", "bytes $startFrom-$endAt/$fileLength")
            response.addHeader("Content-Length", contentLength.toString())
            response.addHeader("Access-Control-Allow-Origin", "*")
            return response
        } else {
            val fis = FileInputStream(file)
            val response = newFixedLengthResponse(Response.Status.OK, mime, fis, fileLength)
            response.addHeader("Content-Disposition", "inline; filename=\"${file.name}\"")
            response.addHeader("Accept-Ranges", "bytes")
            response.addHeader("Content-Length", fileLength.toString())
            response.addHeader("Access-Control-Allow-Origin", "*")
            return response
        }
    }

    // ---- Download multiple files or folder as ZIP archive ----
    private fun handleZipDownload(session: IHTTPSession): Response {
        val pathsParam = session.parameters["paths"]?.firstOrNull()
            ?: session.parameters["path"]?.firstOrNull() ?: ""
        if (pathsParam.isEmpty()) return jsonError("No paths specified")

        val pathList = pathsParam.split(",").map { sanitizePath(it) }.filter { it.isNotEmpty() }
        val base = Environment.getExternalStorageDirectory()

        val zipFile = File(context.cacheDir, "files_${System.currentTimeMillis()}.zip")
        try {
            java.util.zip.ZipOutputStream(java.io.FileOutputStream(zipFile)).use { zos ->
                for (p in pathList) {
                    val f = File(base, p)
                    if (f.exists()) {
                        addFileToZip(f, if (f.isDirectory) f.parentFile ?: base else base, zos)
                    }
                }
            }

            val fis = FileInputStream(zipFile)
            val res = newFixedLengthResponse(Response.Status.OK, "application/zip", fis, zipFile.length())
            res.addHeader("Content-Disposition", "attachment; filename=\"files.zip\"")
            res.addHeader("Access-Control-Allow-Origin", "*")
            return res
        } catch (e: Exception) {
            Log.e(TAG, "Error generating zip: ${e.message}", e)
            return jsonError("Error creating zip: ${e.message}")
        }
    }

    private fun addFileToZip(file: File, root: File, zos: java.util.zip.ZipOutputStream) {
        if (file.isDirectory) {
            val children = file.listFiles() ?: return
            for (child in children) {
                addFileToZip(child, root, zos)
            }
        } else {
            val entryName = file.relativeTo(root).path.replace("\\", "/")
            zos.putNextEntry(java.util.zip.ZipEntry(entryName))
            file.inputStream().use { it.copyTo(zos) }
            zos.closeEntry()
        }
    }

    // ---- Handle multipart file upload ----
    private fun handleUpload(session: IHTTPSession): Response {
        val destPath = session.parameters["path"]?.firstOrNull() ?: ""
        val base = Environment.getExternalStorageDirectory()
        val destDir = if (destPath.isEmpty()) base else File(base, sanitizePath(destPath))

        if (!destDir.exists()) destDir.mkdirs()

        val files = mutableMapOf<String, String>()
        session.parseBody(files)

        var saved = 0
        files.forEach { (_, tmpPath) ->
            val params = session.parameters
            val originalName = params["filename"]?.firstOrNull()
                ?: params.keys.firstOrNull { it != "path" }
                ?: "uploaded_${System.currentTimeMillis()}"
            val dest = File(destDir, originalName)
            File(tmpPath).copyTo(dest, overwrite = true)
            saved++
        }

        val result = JSONObject().apply {
            put("success", true)
            put("saved", saved)
        }
        return corsResponse(Response.Status.OK, "application/json", result.toString())
    }

    // ---- Delete a file or directory ----
    private fun deleteFile(relativePath: String): Response {
        val base = Environment.getExternalStorageDirectory()
        val file = File(base, sanitizePath(relativePath))
        val deleted = file.exists() && file.deleteRecursively()
        val result = JSONObject().apply { put("success", deleted) }
        return corsResponse(Response.Status.OK, "application/json", result.toString())
    }

    // ---- Helpers ----
    private fun sanitizePath(path: String): String {
        return path.replace("..", "").replace("//", "/").trimStart('/')
    }

    private fun getMimeType(filename: String): String {
        return when (filename.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            "bmp" -> "image/bmp"
            "ico" -> "image/x-icon"
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "3gp" -> "video/3gpp"
            "mp3" -> "audio/mpeg"
            "aac" -> "audio/aac"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "ogg" -> "audio/ogg"
            "m4a" -> "audio/mp4"
            "pdf" -> "application/pdf"
            "txt", "log" -> "text/plain"
            "md", "markdown" -> "text/markdown"
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "js" -> "application/javascript"
            "json" -> "application/json"
            "xml" -> "application/xml"
            "zip" -> "application/zip"
            "apk" -> "application/vnd.android.package-archive"
            else -> "application/octet-stream"
        }
    }

    private fun corsResponse(status: Response.Status, mime: String, body: String): Response {
        return newFixedLengthResponse(status, mime, body).apply {
            addHeader("Access-Control-Allow-Origin", "*")
            addHeader("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
            addHeader("Access-Control-Allow-Headers", "Content-Type")
        }
    }

    private fun jsonError(msg: String): Response {
        val body = JSONObject().apply {
            put("error", msg)
        }.toString()
        return corsResponse(Response.Status.BAD_REQUEST, "application/json", body)
    }
}
