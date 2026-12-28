# ARTEX Mobile (Standalone Android APK)

Run the **complete** [BaaRai/ARTEX](https://github.com/BaaRai/ARTEX) autonomous AI security testing console directly on an **unrooted Android phone** — **no Termux required**.

## What's Inside the APK

| Component | Details |
| --- | --- |
| **Full ARTEX v2.2.0 Web UI** | All **33 static routes** embedded (Dashboard, Chat, Tasks, Findings, Assets, Traffic, Browser, Commands, LLM Records, Sync, Workspace, Agents, Chat Bridge, Intercept, Approvals, LLM, Logs, MCP, Notify, Settings, Skills, Tools, Login, Setup) |
| **Native `arm64-v8a` Go Backend** | Cross-compiled static `linux/arm64` binary with `-tags "embedui,android_mobile"` + built-in DNS fallback (no `/etc/resolv.conf` required on Android) |
| **Embedded PostgreSQL 18.7** | Self-contained bionic `aarch64` PostgreSQL 18.7 runtime (with `plpgsql`, `pgcrypto`, `pg_trgm`, `citext`, `hstore`, `btree_gin`, etc.) patched to run inside `/data/data/com.artexm/files/usr` |
| **Embedded Shell Runtime** | Bundled `bash`, `coreutils`, `curl`, `grep`, `sed`, `psql`, OpenSSL, ICU & CA certificates |
| **Built-in Background Service** | Android Foreground Service + WakeLock + persistent notification (`Restart` / `Stop` actions) |
| **Built-in Live Terminal** | Real-time streaming `[ARTEX]`, `[PG]`, `[SYS]`, `[SH]` logs + filter pills + interactive `bash` / `psql` / `curl` shell |
| **Responsive Mobile Fit** | Custom mobile viewport (`viewport-fit=cover`), safe-area insets for notches/gesture bars, scrollable wide tables & code blocks, fullscreen toggle |
| **Built-in Skills & Wordlists** | Upstream ARTEX `skills/` and `wordlists/` pre-packaged |

## Install on Phone (No Termux Needed)

1. **Direct download:** [**`artex-mobile-v2.2.0-arm64.apk`**](https://github.com/AsiaError/Artex-mobile/raw/release-apk/artex-mobile-v2.2.0-arm64.apk) (60.73 MB, `arm64-v8a`, Android 8.0+) — SHA-256: `c2d92db5e8436b025cd13948974b4cb0a257a6329ee5bfb9ff735d685a2c0d84`.
2. Open the APK on your Android phone (`arm64-v8a`, Android 8.0+). Allow *"Install unknown apps"* if prompted.
3. Launch **ARTEX Mobile**:
   - On first launch, it automatically unpacks PostgreSQL 18.7, the ARTEX `arm64` engine, skills, and wordlists into app-private storage (~10–20 seconds).
   - It initializes the local PostgreSQL database, starts PostgreSQL on `127.0.0.1:5432`, and starts ARTEX on `127.0.0.1:8787` (MITM proxy on `127.0.0.1:8788`).
4. Open ARTEX Mobile. The app starts directly in the ARTEX main interface; no username, password, or setup token is required for the on-device WebView. The complete ARTEX navigation is available from the mobile menu.

## Features in Native Shell

- **Console Tab**: Full ARTEX Web UI in WebView with mobile responsive CSS injection, file upload/download, zoom, back-button history, and fullscreen mode.
- **Terminal Tab**: Live background console logs + filter chips (`ALL`, `ARTEX`, `PG`, `SHELL`, `SYS`) + quick commands (`health`, `pg status`, `tables`, `disk`, `procs`, `token`) + interactive command prompt.
- **Control Tab**:
  - Start / Restart / Stop engine
  - 1-tap Setup Token copy
  - **Local Built-in PostgreSQL 18.7** OR **External PostgreSQL DSN** switcher
  - **LAN / Wi-Fi Access** toggle (`0.0.0.0:8787` to view your phone's ARTEX console from a laptop browser)
  - Keep Screen Awake & Auto-Start toggles
  - Clear Web Cache & Safe Factory Reset

## বাংলা নির্দেশিকা (সংক্ষেপে)

1. সরাসরি ডাউনলোড করো: [**`artex-mobile-v2.2.0-arm64.apk`**](https://github.com/AsiaError/Artex-mobile/raw/release-apk/artex-mobile-v2.2.0-arm64.apk) (60.73 MB) — ফোনে ইনস্টল করো (Termux লাগবে না)।
2. অ্যাপ ওপেন করলে প্রথমবার ব্যাকগ্রাউন্ডে **PostgreSQL 18.7**, **bash/curl/psql**, আর সম্পূর্ণ **ARTEX** ইঞ্জিন নিজেই সেটআপ ও চালু হয়ে যাবে।
3. অ্যাপ চালু হলে সরাসরি ARTEX-এর মূল Mobile UI খুলবে; ফোনের লোকাল WebView-তে Username, Password বা Setup Token লাগবে না।
4. উপরের বাঁ পাশের মেনু থেকে ARTEX-এর Dashboard, Chat, Tasks, Agents, Terminal, Logs, Settings-সহ সব বিভাগ ব্যবহার করা যাবে। ব্যাকগ্রাউন্ড Engine চালু থাকবে।

## License

Built as an Android packaging wrapper for [BaaRai/ARTEX](https://github.com/BaaRai/ARTEX) (AGPL-3.0). Upstream modifications are recorded in [`patches/`](patches/).
