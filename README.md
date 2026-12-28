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
| **Background diagnostics** | Captures `[ARTEX]`, `[PG]`, `[SYS]`, `[SH]` logs; native shell is reserved for troubleshooting and is not shown as the main app navigation |
| **Responsive Mobile Fit** | Custom mobile viewport (`viewport-fit=cover`), safe-area insets for notches/gesture bars, scrollable wide tables & code blocks, fullscreen toggle |
| **Built-in Skills & Wordlists** | Upstream ARTEX `skills/` and `wordlists/` pre-packaged |

## Install on Phone (No Termux Needed)

1. **Release download:** [Open ARTEX Mobile Releases](https://github.com/AsiaError/Artex-mobile/releases). A new update-safe signed APK will be published after the repository's stable signing key is configured.
2. Open the APK on your Android phone (`arm64-v8a`, Android 8.0+). Allow *"Install unknown apps"* if prompted.
3. Launch **ARTEX Mobile**:
   - On first launch, it automatically unpacks PostgreSQL 18.7, the ARTEX `arm64` engine, skills, and wordlists into app-private storage (~10–20 seconds).
   - It initializes the local PostgreSQL database, starts PostgreSQL on `127.0.0.1:15432`, and starts ARTEX on `127.0.0.1:18787` (MITM proxy on `127.0.0.1:18788`).
4. Open ARTEX Mobile. The app starts directly in the ARTEX main interface; no username, password, or setup token is required for the on-device WebView. The complete ARTEX navigation is available from the mobile menu.

## Mobile application behavior

- **Main screen**: opens the ARTEX Chat workspace directly. The ARTEX hamburger menu provides the complete Dashboard, Chat, Tasks, Findings, Assets, Agents, Tool Execution, Commands, Tools, and Settings navigation.
- **Background engine**: PostgreSQL and ARTEX continue running in the Android foreground service; task execution and worker status are managed by the ARTEX UI.
- **Native diagnostics**: startup failures expose a View Logs action; native Console, Terminal, and Control tabs are not shown as the primary interface.
- **Local access**: the on-device WebView receives passwordless access. LAN clients retain the normal ARTEX authentication and setup-token flow.

## বাংলা নির্দেশিকা (সংক্ষেপে)

1. সরাসরি ডাউনলোড করো: [**`artex-mobile-v2.2.0-mobile.8-arm64.apk`**](https://github.com/AsiaError/Artex-mobile/releases/download/v2.2.0-mobile.8/artex-mobile-v2.2.0-mobile.8-arm64.apk) (59.7 MB) — ফোনে ইনস্টল করো (Termux লাগবে না)।
2. অ্যাপ ওপেন করলে প্রথমবার ব্যাকগ্রাউন্ডে **PostgreSQL 18.7**, **bash/curl/psql**, আর সম্পূর্ণ **ARTEX** ইঞ্জিন নিজেই সেটআপ ও চালু হয়ে যাবে।
3. অ্যাপ চালু হলে সরাসরি ARTEX-এর মূল Mobile UI খুলবে; ফোনের লোকাল WebView-তে Username, Password বা Setup Token লাগবে না।
4. উপরের বাঁ পাশের মেনু থেকে ARTEX-এর Dashboard, Chat, Tasks, Agents, Tool Execution, Commands, Logs, Settings-সহ সব বিভাগ ব্যবহার করা যাবে। ব্যাকগ্রাউন্ড Engine চালু থাকবে।

## Android isolation limitation

The unrooted Android runtime currently runs ARTEX in **degraded agent-isolation mode** (`-exec-uid -1`). Agent shells, custom tools, MCP stdio servers, and file tools may run with the app server's identity and may access app-private keys, configuration, and database credentials. ARTEX displays its isolation warning in the UI. Do not use this mode with sensitive credentials or real targets until OS-level agent isolation is implemented and verified.

## Release signing requirement

To publish update-safe APKs, configure these GitHub Actions repository secrets: `ARTEX_KEYSTORE_BASE64`, `ARTEX_KEYSTORE_PASSWORD`, `ARTEX_KEY_ALIAS`, and `ARTEX_KEY_PASSWORD`. Keep a secure offline backup of the keystore. The previous releases used runner-generated debug signing keys; those private keys are not stored in this repository, so those builds cannot be guaranteed to accept in-place updates from later signing keys.

## License

Built as an Android packaging wrapper for [BaaRai/ARTEX](https://github.com/BaaRai/ARTEX) (AGPL-3.0). Upstream modifications are recorded in [`patches/`](patches/).
