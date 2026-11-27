# 📁 WiFi File Server — X-plore Style & Cloudflare Remote Tunnel
> **Developed by Amit** ([@amitbiswas8514](https://github.com/amitbiswas8514) / `@decode_with_amit`)  
> Full-featured Android 16 file server app for Android internal storage with dual-pane web explorer, Cloudflare quick tunnel, PIN protection, and Android Quick Settings tile integration.

---

## 🌟 Key Features

| Feature | Description |
|---|---|
| **📁 Dual-Pane Web UI** | Inspired by X-plore WiFi file manager with left storage hierarchy tree and right 3D skeuomorphic folder grid. |
| **📱 Fully Responsive** | Seamlessly adapts between desktop dual-pane and mobile tab switcher (`📁 Folders Tree` / `📄 Files Explorer`). |
| **☁️ Cloudflare Quick Tunnel** | Built-in ARM64 `cloudflared` binary exposes internal storage over public HTTPS (`https://*.trycloudflare.com`) with zero account or port forwarding needed. |
| **🌐 Android DNS & TLS Solved** | Automatically provisions DNS nameservers (`1.1.1.1`, `8.8.8.8`) and Mozilla Root CA store (`cacert.pem`) to bypass Android's lack of `/etc/resolv.conf`. |
| **🔒 Webpage PIN Protection** | Set a 4-8 digit numeric PIN in the Android app. Web visitors must enter PIN on a glassmorphism numpad to access files. |
| **🎛️ Quick Settings Tile** | Add the **File Server** tile to your Android notification shade / control center to toggle server ON/OFF with 1 tap. |
| **🔔 Interactive Notification** | Foreground notification action buttons: `📋 Copy LAN`, `☁️ Copy Link`, and `⏹ Stop`. |
| **📟 Live Console Log Window** | Real-time console logs directly on the app screen showing server status, IP addresses, and `cloudflared` edge events. |
| **⚡ Multi-Format Preview** | In-browser lightbox player for images, 1080p/4K video, audio music, and syntax-highlighted code/text files. |
| **⬆️ Upload & Download** | Drag-and-drop file upload with progress bar, multi-file selection, and batch ZIP/file download. |

---

## 📱 Compatibility & Tech Stack

- **Target SDK**: Android 16 (API 36)
- **Minimum SDK**: Android 8.0 (API 26)
- **Language**: Kotlin + Coroutines
- **HTTP Server**: Embedded NanoHTTPD with CORS & Session Cookie/Header Auth
- **Native Binary**: Linux ARM64 `cloudflared` packaged in `jniLibs/arm64-v8a/libcloudflared.so`
- **Permissions**: `MANAGE_EXTERNAL_STORAGE`, `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS`

---

## 🚀 Getting Started

### 1. Build from Source
```bash
git clone https://github.com/amitbiswas8514/FileServerApp.git
cd FileServerApp
./gradlew assembleDebug
```
The compiled APK will be at `app/build/outputs/apk/debug/app-debug.apk`.

### 2. Install on Device
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 3. Usage
1. Open the app and tap **Start Server**.
2. Grant "All Files Access" when prompted (required on Android 11+ to browse storage).
3. Access files via the local Wi-Fi URL (e.g., `http://192.168.1.136:8080`) on your PC, tablet, or phone browser.
4. Toggle **Cloudflare Tunnel** to generate a public HTTPS URL accessible from anywhere in the world.
5. (Optional) Toggle **Webpage PIN Protection** to set a secure access code.

---

## 👨‍💻 Author

- **Amit Biswas** — [@amitbiswas8514](https://github.com/amitbiswas8514)
- **Socials**: `@decode_with_amit`

## 📄 License
This project is open-source under the MIT License.
