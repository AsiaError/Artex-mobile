package com.artexm

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private enum class Tab { CONSOLE, TERMINAL, CONTROL }

    private val handler = Handler(Looper.getMainLooper())
    private var activeTab = Tab.CONSOLE
    private var activeLogFilter: LogSource? = null
    private var webLoadedOnce = false
    private var fullscreenMode = false
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    private lateinit var rootLayout: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var statusDot: View
    private lateinit var headerSubtitle: TextView
    private lateinit var btnFullscreen: TextView
    private lateinit var contentFrame: FrameLayout
    private lateinit var bottomNav: LinearLayout

    // Tab views
    private lateinit var consoleContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var bootOverlay: LinearLayout
    private lateinit var bootTitle: TextView
    private lateinit var bootMessage: TextView
    private lateinit var bootProgress: ProgressBar
    private lateinit var bootActionBtn: Button
    private lateinit var exitFullscreenBtn: TextView

    private lateinit var terminalContainer: LinearLayout
    private lateinit var logScroll: ScrollView
    private lateinit var logView: TextView
    private lateinit var cmdInput: EditText
    private val filterButtons = LinkedHashMap<LogSource?, TextView>()

    private lateinit var controlContainer: ScrollView
    private lateinit var ctrlPhaseVal: TextView
    private lateinit var ctrlDbVal: TextView
    private lateinit var ctrlConsoleVal: TextView
    private lateinit var ctrlProxyVal: TextView
    private lateinit var ctrlUptimeVal: TextView
    private lateinit var ctrlStorageVal: TextView
    private lateinit var ctrlTokenCard: LinearLayout
    private lateinit var ctrlTokenVal: TextView
    private lateinit var ctrlLanAddrVal: TextView
    private lateinit var externalDsnInput: EditText

    private val tabButtons = LinkedHashMap<Tab, LinearLayout>()
    private val tabLabels = LinkedHashMap<Tab, TextView>()
    private val tabIcons = LinkedHashMap<Tab, TextView>()

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = filePathCallback
        filePathCallback = null
        if (cb == null) return@registerForActivityResult
        if (result.resultCode == RESULT_OK && result.data != null) {
            val data = result.data!!
            val uris = ArrayList<Uri>()
            data.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { uris.add(it) }
                }
            }
            if (uris.isEmpty() && data.data != null) {
                uris.add(data.data!!)
            }
            cb.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
        } else {
            cb.onReceiveValue(null)
        }
    }

    private val stateListener: () -> Unit = { refreshUiState() }
    private val logListener: (LogLine) -> Unit = { entry -> appendLogToView(entry) }
    private val uptimeTicker = object : Runnable {
        override fun run() {
            if (::ctrlUptimeVal.isInitialized && activeTab == Tab.CONTROL) {
                ctrlUptimeVal.text = AppState.formatUptime()
            }
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (AppPrefs.keepAwake(this)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        buildUi()
        setContentView(rootLayout)

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        AppState.addStateListener(stateListener)
        AppState.addLogListener(logListener)
        rebuildLogView()
        switchTab(Tab.CONSOLE)
        refreshUiState()

        if (AppPrefs.autoStart(this)) {
            ArtexService.startEngine(this)
        }
        requestInitialPermissionsIfNeeded()
        handler.post(uptimeTicker)
    }

    override fun onDestroy() {
        handler.removeCallbacks(uptimeTicker)
        AppState.removeStateListener(stateListener)
        AppState.removeLogListener(logListener)
        if (::webView.isInitialized) {
            webView.destroy()
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (fullscreenMode) {
            toggleFullscreen(false)
            return
        }
        if (activeTab == Tab.CONSOLE && ::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
            return
        }
        if (activeTab != Tab.CONSOLE) {
            switchTab(Tab.CONSOLE)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // -------------------------------------------------------------------------
    // UI Construction (pure programmatic Material-dark, zero XML bloat)
    // -------------------------------------------------------------------------

    private fun buildUi() {
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(cBg)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        topBar = buildTopBar()
        // Full-screen ARTEX UI: native runtime controls are not the app home screen.
        topBar.visibility = View.GONE
        rootLayout.addView(topBar)

        contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        consoleContainer = buildConsoleView()
        terminalContainer = buildTerminalView()
        controlContainer = buildControlView()

        contentFrame.addView(consoleContainer)
        contentFrame.addView(terminalContainer)
        contentFrame.addView(controlContainer)
        rootLayout.addView(contentFrame)

        bottomNav = buildBottomNav()
        bottomNav.visibility = View.GONE
        rootLayout.addView(bottomNav)
    }

    private fun buildTopBar(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(cSurface)
            setPadding(dp(12), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)
            )

            statusDot = View(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply {
                    marginEnd = dp(8)
                }
                background = circleDrawable(cWarn)
            }
            addView(statusDot)

            val titleCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            titleCol.addView(TextView(context).apply {
                text = "ARTEX Mobile"
                setTextColor(cText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
            })
            headerSubtitle = TextView(context).apply {
                text = "Initializing…"
                setTextColor(cMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                isSingleLine = true
            }
            titleCol.addView(headerSubtitle)
            addView(titleCol)

            addView(headerActionChip("↻") {
                if (activeTab == Tab.CONSOLE && AppState.phase == EnginePhase.RUNNING) {
                    loadMobileHome()
                } else {
                    ArtexService.restartEngine(context)
                    toast("Restarting engine…")
                }
            })
            btnFullscreen = headerActionChip("⛶") {
                toggleFullscreen(!fullscreenMode)
            }
            addView(btnFullscreen)
        }
    }

    private fun headerActionChip(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(cText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            background = roundedDrawable(cSurfaceAlt, cBorder, 8f)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(32)).apply {
                marginStart = dp(6)
            }
            setOnClickListener { onClick() }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildConsoleView(): FrameLayout {
        val frame = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(cBg)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                // ARTEX is served from the app-local HTTP loopback server; the WebView
                // does not need direct file:// access or insecure mixed-content loads.
                allowFileAccess = false
                allowContentAccess = true
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = true
                displayZoomControls = false
                setSupportZoom(true)
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
                mediaPlaybackRequiresUserGesture = false
            }
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return false
                    val host = uri.host ?: ""
                    val isLocal = host == "127.0.0.1" || host == "localhost" || host == "::1"
                    return if (isLocal) {
                        false
                    } else {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, uri))
                        } catch (_: Throwable) {}
                        true
                    }
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (url != null) {
                        AppState.appendLog(LogSource.SYS, "WebView navigation started: $url")
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (url != null) {
                        AppState.appendLog(LogSource.SYS, "WebView navigation finished: $url")
                    }
                    injectMobileResponsiveCss(view)
                    if (AppState.phase == EnginePhase.RUNNING) {
                        bootOverlay.visibility = View.GONE
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: android.webkit.WebResourceResponse?,
                ) {
                    if (request?.isForMainFrame == true) {
                        AppState.appendLog(
                            LogSource.SYS,
                            "WebView main-frame HTTP error ${errorResponse?.statusCode ?: -1} at ${request.url}",
                            isError = true,
                        )
                    }
                    super.onReceivedHttpError(view, request, errorResponse)
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    if (request?.isForMainFrame == true) {
                        val code = error?.errorCode ?: -1
                        val description = error?.description?.toString() ?: "Unknown WebView error"
                        AppState.appendLog(
                            LogSource.SYS,
                            "Main page load failed ($code): $description",
                            isError = true,
                        )
                        if (AppState.phase == EnginePhase.RUNNING) {
                            bootTitle.text = "Unable to load ARTEX"
                            bootMessage.text = "The engine is still running, but the main page could not be opened. Check View Logs, then tap Retry Open."
                            bootProgress.visibility = View.GONE
                            bootActionBtn.text = "Retry Open"
                            bootActionBtn.visibility = View.VISIBLE
                            bootOverlay.visibility = View.VISIBLE
                        }
                    }
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    callback: ValueCallback<Array<Uri>>?,
                    params: FileChooserParams?,
                ): Boolean {
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = callback
                    return try {
                        val intent = params?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                            type = "*/*"
                            addCategory(Intent.CATEGORY_OPENABLE)
                        }
                        fileChooserLauncher.launch(intent)
                        true
                    } catch (_: Throwable) {
                        filePathCallback = null
                        false
                    }
                }

                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    if (consoleMessage != null && consoleMessage.messageLevel() != ConsoleMessage.MessageLevel.LOG) {
                        AppState.appendLog(
                            LogSource.SYS,
                            "WebView JS ${consoleMessage.messageLevel()}: ${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})",
                            isError = consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR,
                        )
                    }
                    return true
                }
            }

            setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                try {
                    val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    val req = DownloadManager.Request(Uri.parse(url)).apply {
                        setMimeType(mimetype)
                        addRequestHeader("User-Agent", userAgent)
                        addRequestHeader("Authorization", "Bearer artex-mobile-local")
                        CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
                        setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "artex-export")
                    }
                    dm.enqueue(req)
                    toast("Download started…")
                } catch (_: Throwable) {
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Throwable) {}
                }
            }
        }
        frame.addView(webView)

        // Boot / Loading overlay
        bootOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(cBg)
            setPadding(dp(28), dp(24), dp(28), dp(24))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )

            addView(TextView(context).apply {
                text = "ARTEX"
                setTextColor(cAccent)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
                typeface = Typeface.MONOSPACE
                letterSpacing = 0.25f
                gravity = Gravity.CENTER
            })
            addView(TextView(context).apply {
                text = "MOBILE ENGINE · PG 18.7 + WEB UI"
                setTextColor(cMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4); bottomMargin = dp(24) }
            })

            bootTitle = TextView(context).apply {
                text = "Preparing standalone runtime…"
                setTextColor(cText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            }
            addView(bootTitle)

            bootMessage = TextView(context).apply {
                text = "First run unpacks PostgreSQL 18.7 & ARTEX arm64 locally"
                setTextColor(cMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6); bottomMargin = dp(18) }
            }
            addView(bootMessage)

            bootProgress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = 5
                isIndeterminate = false
                progressTintList = android.content.res.ColorStateList.valueOf(cAccent)
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(cSurfaceAlt)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(8)
                )
            }
            addView(bootProgress)

            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(24) }
            }
            bootActionBtn = styledButton("Start Engine", cAccent, cBg) {
                if (AppState.phase == EnginePhase.RUNNING) {
                    bootOverlay.visibility = View.GONE
                    loadMobileHome()
                } else {
                    ArtexService.startEngine(context)
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)
                ).apply { marginEnd = dp(10) }
            }
            btnRow.addView(bootActionBtn)
            btnRow.addView(styledButton("View Logs", cSurfaceAlt, cText) {
                switchTab(Tab.TERMINAL)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)
                )
            })
            addView(btnRow)
        }
        frame.addView(bootOverlay)

        // Floating pill to exit fullscreen
        exitFullscreenBtn = TextView(this).apply {
            text = "Exit Fullscreen"
            setTextColor(cText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = roundedDrawable(Color.parseColor("#CC111824"), cAccent, 18f)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END,
            ).apply {
                setMargins(0, 0, dp(14), dp(14))
            }
            setOnClickListener { toggleFullscreen(false) }
        }
        frame.addView(exitFullscreenBtn)

        return frame
    }

    private fun buildTerminalView(): LinearLayout {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#070A0F"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
        }

        // Filter bar
        val filterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(cSurface)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val filters: List<Pair<LogSource?, String>> = listOf(
            null to "ALL",
            LogSource.ARTEX to "ARTEX",
            LogSource.PG to "PG",
            LogSource.SH to "SHELL",
            LogSource.SYS to "SYS",
        )
        for ((src, label) in filters) {
            val chip = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), dp(5), dp(10), dp(5))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
                setOnClickListener {
                    activeLogFilter = src
                    updateFilterChips()
                    rebuildLogView()
                }
            }
            filterButtons[src] = chip
            filterRow.addView(chip)
        }
        filterRow.addView(TextView(this).apply {
            text = "Copy"
            setTextColor(cBlue)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = roundedDrawable(cSurfaceAlt, cBorder, 14f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener { copyText("ARTEX Logs", logView.text.toString()) }
        })
        filterRow.addView(TextView(this).apply {
            text = "Clear"
            setTextColor(cMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = roundedDrawable(cSurfaceAlt, cBorder, 14f)
            setOnClickListener {
                AppState.clearLogs()
                rebuildLogView()
            }
        })
        filterScroll.addView(filterRow)
        col.addView(filterScroll)
        updateFilterChips()

        // Monospace scrolling log area
        logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextIsSelectable(true)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        logScroll.addView(logView)
        col.addView(logScroll)

        // Quick command chips
        val quickScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(cSurface)
            setPadding(dp(8), dp(5), dp(8), dp(5))
        }
        val quickRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val quickCmds = listOf(
            "health" to "curl -sS http://127.0.0.1:${AppPrefs.consolePort(this)}/api/health; echo",
            "pg status" to "pg_isready -h 127.0.0.1 -p ${AppPrefs.pgPort(this)}",
            "tables" to "psql -c '\\dt'",
            "disk" to "du -sh ~/../* 2>/dev/null || df -h",
            "procs" to "ps -ef 2>/dev/null | head -n 20",
            "token" to "echo \"Setup token: ${if (AppState.setupToken.isNotBlank()) AppState.setupToken else "(check ARTEX logs)"}\"",
        )
        for ((lbl, cmd) in quickCmds) {
            quickRow.addView(TextView(this).apply {
                text = lbl
                setTextColor(cAccent)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                setPadding(dp(9), dp(4), dp(9), dp(4))
                background = roundedDrawable(cSurfaceAlt, cBorder, 10f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
                setOnClickListener {
                    if (lbl == "token" && AppState.setupToken.isNotBlank()) {
                        copyText("ARTEX Setup Token", AppState.setupToken)
                    } else {
                        ShellRunner.run(context, cmd)
                    }
                }
            })
        }
        quickScroll.addView(quickRow)
        col.addView(quickScroll)

        // Interactive bash input bar
        val inputBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(cSurfaceAlt)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        inputBar.addView(TextView(this).apply {
            text = "$ "
            setTextColor(cAccent)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        })
        cmdInput = EditText(this).apply {
            hint = "Run bash / psql / curl command…"
            setHintTextColor(cMuted)
            setTextColor(cText)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = null
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEND ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    runInputCommand()
                    true
                } else false
            }
        }
        inputBar.addView(cmdInput)
        inputBar.addView(styledButton("Run", cAccent, cBg) {
            runInputCommand()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)
            ).apply { marginStart = dp(6) }
            setPadding(dp(12), 0, dp(12), 0)
        })
        col.addView(inputBar)

        return col
    }

    private fun buildControlView(): ScrollView {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(cBg)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(28))
        }

        // Status card
        val statusCard = card()
        statusCard.addView(sectionTitle("ENGINE STATUS"))
        val p1 = kvRow("State"); ctrlPhaseVal = p1.second; statusCard.addView(p1.first)
        val p2 = kvRow("PostgreSQL 18.7"); ctrlDbVal = p2.second; statusCard.addView(p2.first)
        val p3 = kvRow("Web Console"); ctrlConsoleVal = p3.second; statusCard.addView(p3.first)
        val p4 = kvRow("MITM Proxy"); ctrlProxyVal = p4.second; statusCard.addView(p4.first)
        val p5 = kvRow("Uptime"); ctrlUptimeVal = p5.second; statusCard.addView(p5.first)
        val p6 = kvRow("App Storage"); ctrlStorageVal = p6.second; statusCard.addView(p6.first)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        btnRow.addView(styledButton("Start", cOk, Color.WHITE) {
            ArtexService.startEngine(this)
            toast("Starting engine…")
        }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) } })
        btnRow.addView(styledButton("Restart", cAccent, Color.WHITE) {
            ArtexService.restartEngine(this)
            toast("Restarting engine…")
        }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) } })
        btnRow.addView(styledButton("Stop", cErr, Color.WHITE) {
            ArtexService.stopEngine(this)
            toast("Stopping engine…")
        }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f) })
        statusCard.addView(btnRow)
        col.addView(statusCard)

        // Setup Token card (auto-captured from startup logs)
        ctrlTokenCard = card().apply { visibility = View.GONE }
        ctrlTokenCard.addView(sectionTitle("FIRST-RUN SETUP TOKEN"))
        ctrlTokenVal = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            setTextColor(cAccent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextIsSelectable(true)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedDrawable(cBg, cBorder, 8f)
        }
        ctrlTokenCard.addView(ctrlTokenVal)
        ctrlTokenCard.addView(styledButton("Copy Setup Token", cAccent, Color.WHITE) {
            copyText("ARTEX Setup Token", AppState.setupToken)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(38)
            ).apply { topMargin = dp(8) }
        })
        col.addView(ctrlTokenCard)

        // Database & Network settings card
        val netCard = card()
        netCard.addView(sectionTitle("NETWORK & RUNTIME"))
        netCard.addView(switchRow("Allow LAN / Wi-Fi Access", AppPrefs.lanAccess(this)) { checked ->
            AppPrefs.setLanAccess(this, checked)
            updateLanText()
            toast("Restart engine to apply bind address")
        })
        ctrlLanAddrVal = TextView(this).apply {
            setTextColor(cMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setPadding(0, 0, 0, dp(8))
        }
        netCard.addView(ctrlLanAddrVal)
        updateLanText()

        netCard.addView(switchRow("Keep Screen Awake", AppPrefs.keepAwake(this)) { checked ->
            AppPrefs.setKeepAwake(this, checked)
            if (checked) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        })
        netCard.addView(switchRow("Auto-Start on Open", AppPrefs.autoStart(this)) { checked ->
            AppPrefs.setAutoStart(this, checked)
        })
        col.addView(netCard)

        // External PostgreSQL option card
        val dbCard = card()
        dbCard.addView(sectionTitle("DATABASE SOURCE"))
        dbCard.addView(switchRow("Use External PostgreSQL DSN", AppPrefs.useExternalDb(this)) { checked ->
            AppPrefs.setUseExternalDb(this, checked)
            toast(if (checked) "External DSN enabled — restart engine" else "Built-in PG 18.7 enabled — restart engine")
        })
        externalDsnInput = EditText(this).apply {
            hint = "postgres://user:pass@host:5432/artex?sslmode=disable"
            setText(AppPrefs.externalDsn(this@MainActivity))
            setHintTextColor(cMuted)
            setTextColor(cText)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = roundedDrawable(cBg, cBorder, 8f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(8) }
        }
        dbCard.addView(externalDsnInput)
        dbCard.addView(styledButton("Save DSN & Restart", cSurfaceAlt, cAccent) {
            AppPrefs.setExternalDsn(this, externalDsnInput.text.toString())
            ArtexService.restartEngine(this)
            toast("Saved DSN & restarting…")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(38)
            )
        })
        col.addView(dbCard)

        // Maintenance card
        val maintCard = card()
        maintCard.addView(sectionTitle("MAINTENANCE"))
        maintCard.addView(styledButton("Open Console in Browser", cSurfaceAlt, cText) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(AppPrefs.consoleUrl(this))))
            } catch (_: Throwable) {
                toast("No external browser found")
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(38)
            ).apply { bottomMargin = dp(8) }
        })
        maintCard.addView(styledButton("Grant Storage & Battery Permissions", cSurfaceAlt, cAccent) {
            openSystemStorageAndBatteryPermissions()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(38)
            ).apply { bottomMargin = dp(8) }
        })
        maintCard.addView(styledButton("Clear Web Cache", cSurfaceAlt, cText) {
            webView.clearCache(true)
            toast("WebView cache cleared")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(38)
            ).apply { bottomMargin = dp(8) }
        })
        maintCard.addView(styledButton("Reset Local Database & Keys", Color.parseColor("#FEE2E2"), cErr) {
            AlertDialog.Builder(this)
                .setTitle("Reset Database?")
                .setMessage("This deletes all local PostgreSQL data, tasks, findings, and keys, then re-initializes a fresh database.")
                .setPositiveButton("Reset") { _, _ ->
                    ArtexService.stopEngine(this)
                    handler.postDelayed({
                        RuntimeInstaller.resetDatabase(this)
                        ArtexService.startEngine(this)
                        toast("Resetting and restarting…")
                    }, 1200L)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(38)
            )
        })
        col.addView(maintCard)

        scroll.addView(col)
        return scroll
    }

    private fun buildBottomNav(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(cSurface)
            setPadding(0, dp(4), 0, dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)
            )

            addView(buildTabItem(Tab.CONSOLE, "◈", "Console"))
            addView(buildTabItem(Tab.TERMINAL, ">_", "Terminal"))
            addView(buildTabItem(Tab.CONTROL, "⚙", "Control"))
        }
    }

    private fun buildTabItem(tab: Tab, icon: String, label: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener { switchTab(tab) }

            val ic = TextView(context).apply {
                text = icon
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = if (tab == Tab.TERMINAL) Typeface.MONOSPACE else Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            }
            val lb = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                gravity = Gravity.CENTER
            }
            addView(ic)
            addView(lb)
            tabButtons[tab] = this
            tabIcons[tab] = ic
            tabLabels[tab] = lb
        }
    }

    // -------------------------------------------------------------------------
    // State & Tab Handling
    // -------------------------------------------------------------------------

    private fun switchTab(tab: Tab) {
        activeTab = tab
        consoleContainer.visibility = if (tab == Tab.CONSOLE) View.VISIBLE else View.GONE
        terminalContainer.visibility = if (tab == Tab.TERMINAL) View.VISIBLE else View.GONE
        controlContainer.visibility = if (tab == Tab.CONTROL) View.VISIBLE else View.GONE

        for ((t, ic) in tabIcons) {
            val active = t == tab
            ic.setTextColor(if (active) cAccent else cMuted)
            tabLabels[t]?.setTextColor(if (active) cAccent else cMuted)
        }
        if (tab == Tab.TERMINAL) {
            scrollLogsToBottom()
        } else if (tab == Tab.CONTROL) {
            ctrlStorageVal.text = RuntimeInstaller.storageUsageMb(this)
            ctrlUptimeVal.text = AppState.formatUptime()
            updateLanText()
        }
    }

    private fun toggleFullscreen(enabled: Boolean) {
        fullscreenMode = enabled
        topBar.visibility = if (enabled) View.GONE else View.VISIBLE
        bottomNav.visibility = if (enabled) View.GONE else View.VISIBLE
        exitFullscreenBtn.visibility = if (enabled) View.VISIBLE else View.GONE
    }

    private fun loadMobileHome() {
        val baseUrl = AppPrefs.consoleUrl(this)
        val token = AppPrefs.mobileSessionToken(this)
        val cookieManager = CookieManager.getInstance()
        val cookie = "artex_mobile_session=$token; Path=/; SameSite=Lax; HttpOnly"
        cookieManager.setCookie(baseUrl, cookie) { accepted ->
            cookieManager.flush()
            val storedCookies = cookieManager.getCookie(baseUrl).orEmpty()
            val sessionCookieReady = storedCookies.split(";").any { it.trim() == "artex_mobile_session=$token" }
            if (accepted && sessionCookieReady) {
                AppState.appendLog(LogSource.SYS, "Private WebView session cookie established.")
                webView.loadUrl("$baseUrl/chat/")
            } else {
                AppState.appendLog(
                    LogSource.SYS,
                    "Unable to persist the private WebView session cookie (accepted=$accepted, stored=${sessionCookieReady}).",
                    isError = true,
                )
                bootTitle.text = "Unable to open secure local session"
                bootMessage.text = "The private local session could not be established. Restart ARTEX Mobile and try again."
                bootProgress.visibility = View.GONE
                bootActionBtn.text = "Retry Open"
                bootActionBtn.visibility = View.VISIBLE
                bootOverlay.visibility = View.VISIBLE
            }
        }
    }

    private fun refreshUiState() {
        val phase = AppState.phase
        headerSubtitle.text = AppState.statusMessage

        val dotColor = when (phase) {
            EnginePhase.RUNNING -> cOk
            EnginePhase.ERROR -> cErr
            EnginePhase.STOPPED -> cMuted
            else -> cWarn
        }
        statusDot.background = circleDrawable(dotColor)

        // Console overlay & auto-load
        if (phase == EnginePhase.RUNNING) {
            bootOverlay.visibility = View.GONE
            if (!webLoadedOnce) {
                webLoadedOnce = true
                loadMobileHome()
            }
        } else {
            bootOverlay.visibility = View.VISIBLE
            bootTitle.text = when (phase) {
                EnginePhase.STOPPED -> "Engine is stopped"
                EnginePhase.INSTALLING -> "Setting up ARTEX Mobile"
                EnginePhase.STARTING_DB -> "Starting PostgreSQL 18.7"
                EnginePhase.STARTING_ARTEX -> "Starting ARTEX Backend"
                EnginePhase.ERROR -> "Engine hit an error"
                EnginePhase.RUNNING -> "Running"
            }
            bootMessage.text = if (phase == EnginePhase.ERROR) {
                val tail = AppState.snapshotLogs().takeLast(5).joinToString("\n") { "[${it.source.tag}] ${it.text}" }
                if (tail.isNotBlank()) "${AppState.statusMessage}\n\n$tail" else AppState.statusMessage
            } else {
                AppState.statusMessage
            }
            bootProgress.progress = AppState.installProgress
            bootActionBtn.visibility = if (phase == EnginePhase.STOPPED || phase == EnginePhase.ERROR) {
                View.VISIBLE
            } else View.GONE
            bootActionBtn.text = if (phase == EnginePhase.ERROR) "Retry Start" else "Start Engine"
        }

        // Control cards
        if (::ctrlPhaseVal.isInitialized) {
            ctrlPhaseVal.text = phase.name
            ctrlPhaseVal.setTextColor(dotColor)
            ctrlDbVal.text = if (AppState.pgHealthy) "● Ready (:${AppPrefs.pgPort(this)})" else "○ Offline"
            ctrlDbVal.setTextColor(if (AppState.pgHealthy) cOk else cMuted)
            ctrlConsoleVal.text = if (AppState.artexHealthy) "● ${AppPrefs.consoleUrl(this)}" else "○ Offline"
            ctrlConsoleVal.setTextColor(if (AppState.artexHealthy) cOk else cMuted)
            ctrlProxyVal.text = "127.0.0.1:${AppPrefs.proxyPort(this)}"
            ctrlUptimeVal.text = AppState.formatUptime()
            ctrlStorageVal.text = RuntimeInstaller.storageUsageMb(this)

            if (AppState.setupToken.isNotBlank()) {
                ctrlTokenCard.visibility = View.VISIBLE
                ctrlTokenVal.text = AppState.setupToken
            } else {
                ctrlTokenCard.visibility = View.GONE
            }
        }
    }

    private fun updateLanText() {
        if (!::ctrlLanAddrVal.isInitialized) return
        val port = AppPrefs.consolePort(this)
        ctrlLanAddrVal.text = if (AppPrefs.lanAccess(this)) {
            "LAN URL: http://${findLocalIp()}:$port"
        } else {
            "Local only: http://127.0.0.1:$port"
        }
    }

    private fun findLocalIp(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        return a.hostAddress ?: "127.0.0.1"
                    }
                }
            }
        } catch (_: Throwable) {}
        return "127.0.0.1"
    }

    private fun injectMobileResponsiveCss(view: WebView?) {
        val js = """
            (function(){
              try {
                document.documentElement.classList.remove('dark');
                document.documentElement.style.colorScheme = 'light';
              } catch(e) {}
              if (document.getElementById('artex-mobile-fit')) return;
              var st = document.createElement('style');
              st.id = 'artex-mobile-fit';
              st.textContent = `
                html, body { max-width: 100vw !important; overflow-x: hidden !important; color-scheme: light !important; }
                table { display: block !important; width: 100% !important; overflow-x: auto !important; -webkit-overflow-scrolling: touch; }
                pre { max-width: 100% !important; overflow-x: auto !important; }
                [role="dialog"] { max-width: calc(100vw - 16px) !important; max-height: calc(100dvh - 24px) !important; overflow-y: auto !important; }
              `;
              document.head.appendChild(st);
            })();
        """.trimIndent()
        view?.evaluateJavascript(js, null)
    }

    // -------------------------------------------------------------------------
    // Terminal Helpers
    // -------------------------------------------------------------------------

    private fun runInputCommand() {
        val cmd = cmdInput.text.toString().trim()
        if (cmd.isEmpty()) return
        cmdInput.setText("")
        ShellRunner.run(this, cmd)
    }

    private fun updateFilterChips() {
        for ((src, chip) in filterButtons) {
            val active = src == activeLogFilter
            chip.background = roundedDrawable(if (active) cAccent else cSurfaceAlt, if (active) cAccent else cBorder, 14f)
            chip.setTextColor(if (active) cBg else cText)
        }
    }

    private fun rebuildLogView() {
        val sb = SpannableStringBuilder()
        val items = AppState.snapshotLogs()
        for (line in items) {
            if (activeLogFilter != null && line.source != activeLogFilter) continue
            appendFormattedLine(sb, line)
        }
        logView.text = sb
        scrollLogsToBottom()
    }

    private fun appendLogToView(entry: LogLine) {
        if (activeLogFilter != null && entry.source != activeLogFilter) return
        val sb = SpannableStringBuilder()
        appendFormattedLine(sb, entry)
        logView.append(sb)
        if (activeTab == Tab.TERMINAL) {
            scrollLogsToBottom()
        }
    }

    private fun appendFormattedLine(sb: SpannableStringBuilder, entry: LogLine) {
        val prefix = "${entry.timestamp} [${entry.source.tag}] "
        val start = sb.length
        sb.append(prefix)
        val tagColor = when (entry.source) {
            LogSource.PG -> cBlue
            LogSource.ARTEX -> cAccent
            LogSource.SH -> cWarn
            LogSource.SYS -> cMuted
        }
        sb.setSpan(ForegroundColorSpan(tagColor), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val textStart = sb.length
        sb.append(entry.text).append('\n')
        if (entry.isError) {
            sb.setSpan(ForegroundColorSpan(cErr), textStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun scrollLogsToBottom() {
        logScroll.post {
            logScroll.fullScroll(View.FOCUS_DOWN)
        }
    }

    // -------------------------------------------------------------------------
    // Small View Builders & Styling
    // -------------------------------------------------------------------------

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = roundedDrawable(cSurface, cBorder, 12f)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) }
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(cMuted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.08f
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) }
    }

    private fun kvRow(label: String): Pair<LinearLayout, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, dp(3))
        }
        row.addView(TextView(this).apply {
            text = label
            setTextColor(cMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val value = TextView(this).apply {
            text = "—"
            setTextColor(cText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
        }
        row.addView(value)
        return row to value
    }

    private fun switchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        row.addView(TextView(this).apply {
            text = label
            setTextColor(cText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val sw = Switch(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        }
        row.addView(sw)
        return row
    }

    private fun styledButton(label: String, bg: Int, fg: Int, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedDrawable(bg, Color.TRANSPARENT, 8f)
            minHeight = 0
            minimumHeight = 0
            setOnClickListener { onClick() }
        }
    }

    private fun copyText(label: String, text: String) {
        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cb.setPrimaryClip(ClipData.newPlainText(label, text))
        toast("$label copied")
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun roundedDrawable(fill: Int, stroke: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, radiusDp, resources.displayMetrics)
            if (stroke != Color.TRANSPARENT) {
                setStroke(dp(1), stroke)
            }
        }

    private fun circleDrawable(color: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }

    private fun requestInitialPermissionsIfNeeded() {
        val perms = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else if (Build.VERSION.SDK_INT < 29) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        if (perms.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), 1001)
        }

        val prefs = getSharedPreferences("artex_mobile_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("prompted_sys_perms", false)) {
            prefs.edit().putBoolean("prompted_sys_perms", true).apply()
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val needsBattery = !pm.isIgnoringBatteryOptimizations(packageName)
            if (needsBattery) {
                AlertDialog.Builder(this)
                    .setTitle("Background execution")
                    .setMessage("Allow unrestricted battery usage so the ARTEX engine and running tasks can continue while the app is in the background. You can choose Later and change this in Android settings.")
                    .setPositiveButton("Allow") { _, _ ->
                        openSystemStorageAndBatteryPermissions()
                    }
                    .setNegativeButton("Later", null)
                    .show()
            }
        }
    }

    private fun openSystemStorageAndBatteryPermissions() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
            }
        } catch (_: Throwable) {}


    }

    private val cBg = Color.parseColor("#FFFFFF")
    private val cSurface = Color.parseColor("#F8FAFC")
    private val cSurfaceAlt = Color.parseColor("#F1F5F9")
    private val cBorder = Color.parseColor("#E2E8F0")
    private val cAccent = Color.parseColor("#0D9488")
    private val cBlue = Color.parseColor("#0284C7")
    private val cOk = Color.parseColor("#059669")
    private val cWarn = Color.parseColor("#D97706")
    private val cErr = Color.parseColor("#DC2626")
    private val cText = Color.parseColor("#0F172A")
    private val cMuted = Color.parseColor("#64748B")
}
