package com.metallummobile

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder

data class SavedPage(
    val title: String,
    val url: String,
    val archivePath: String? = null
)

data class TrailStep(
    val title: String,
    val url: String,
    val category: String,
    val accentHex: String
)

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var searchInput: EditText
    private lateinit var searchTypeSpinner: Spinner
    private lateinit var progressBar: ProgressBar
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var btnBookmark: Button
    private lateinit var btnInvertLogo: Button
    private lateinit var btnThemeToggle: Button

    // Breadcrumb trail views & state
    private lateinit var trailSection: LinearLayout
    private lateinit var trailHeader: LinearLayout
    private lateinit var trailSummaryText: TextView
    private lateinit var btnClearTrail: TextView
    private lateinit var trailToggleIcon: TextView
    private lateinit var trailScrollView: HorizontalScrollView
    private lateinit var trailContainer: LinearLayout

    private val trailSteps = mutableListOf<TrailStep>()
    private var activeTrailIndex = -1
    private var isTrailExpanded = true
    private var pendingTrailJumpIndex: Int? = null
    private val maxTrailSteps = 30

    // Hybrid anti-flash state
    private var documentStartScriptHandler: ScriptHandler? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private var pendingRevealRunnable: Runnable? = null
    private var isCurtainActive = false

    private val searchTypes = listOf(
        "Band" to "band_name",
        "Album" to "album_title",
        "Song" to "song_title",
        "Genre" to "band_genre",
        "Theme" to "band_themes"
    )

    private val prefsName = "metallum_bookmarks_prefs"
    private val bookmarksKey = "bookmarks_json"
    private val invertLogosKey = "invert_logos"
    private val amoledThemeKey = "use_amoled_theme"

    private var isLogoInverted = false
    private var useAmoledTheme = true

    private val offlineDir: File
        get() = File(filesDir, "offline_pages").apply { if (!exists()) mkdirs() }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        searchInput = findViewById(R.id.searchInput)
        searchTypeSpinner = findViewById(R.id.searchTypeSpinner)
        progressBar = findViewById(R.id.progressBar)
        swipeRefresh = findViewById(R.id.swipeRefresh)
        btnBookmark = findViewById(R.id.btnBookmark)
        btnInvertLogo = findViewById(R.id.btnInvertLogo)
        btnThemeToggle = findViewById(R.id.btnThemeToggle)

        trailSection = findViewById(R.id.trailSection)
        trailHeader = findViewById(R.id.trailHeader)
        trailSummaryText = findViewById(R.id.trailSummaryText)
        btnClearTrail = findViewById(R.id.btnClearTrail)
        trailToggleIcon = findViewById(R.id.trailToggleIcon)
        trailScrollView = findViewById(R.id.trailScrollView)
        trailContainer = findViewById(R.id.trailContainer)

        setupSearchControls()
        setupLogoInvertToggle()
        setupThemeToggle()
        setupBreadcrumbControls()
        setupWebView()
        setupBottomBar()
        setupBackNavigation()

        val sharedText = extractSharedText(intent)
        if (!sharedText.isNullOrBlank()) {
            searchInput.setText(sharedText)
            performSearch(sharedText)
        } else {
            updateCacheMode()
            webView.loadUrl("https://www.metal-archives.com/")
        }
    }

    override fun onDestroy() {
        pendingRevealRunnable?.let { uiHandler.removeCallbacks(it) }
        pendingRevealRunnable = null
        documentStartScriptHandler?.remove()
        documentStartScriptHandler = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val sharedText = extractSharedText(intent)
        if (!sharedText.isNullOrBlank()) {
            searchInput.setText(sharedText)
            performSearch(sharedText)
        }
    }

    private fun extractSharedText(intent: Intent?): String? {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            return intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
        }
        return null
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun updateCacheMode() {
        webView.settings.cacheMode = if (isOnline()) {
            WebSettings.LOAD_DEFAULT
        } else {
            WebSettings.LOAD_CACHE_ELSE_NETWORK
        }
    }

    private fun applyViewportMode() {
        webView.settings.useWideViewPort = !useAmoledTheme
        webView.settings.loadWithOverviewMode = !useAmoledTheme
    }

    private fun showLoadingCurtain() {
        if (!useAmoledTheme) return
        webView.animate().cancel()
        webView.alpha = 0f
        isCurtainActive = true
        // Safety reveal so slow connections or Cloudflare checks never stay hidden
        scheduleReveal(1800L)
    }

    private fun scheduleReveal(delayMs: Long) {
        pendingRevealRunnable?.let { uiHandler.removeCallbacks(it) }
        val runnable = Runnable { revealWebView() }
        pendingRevealRunnable = runnable
        uiHandler.postDelayed(runnable, delayMs)
    }

    private fun revealWebView() {
        pendingRevealRunnable?.let { uiHandler.removeCallbacks(it) }
        pendingRevealRunnable = null
        if (!isCurtainActive && webView.alpha >= 0.99f) return
        isCurtainActive = false
        webView.animate().cancel()
        webView.animate()
            .alpha(1f)
            .setDuration(130L)
            .start()
    }

    private fun syncDocumentStartScript() {
        documentStartScriptHandler?.remove()
        documentStartScriptHandler = null

        if (!useAmoledTheme) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return

        val allowedOrigins = setOf(
            "https://www.metal-archives.com",
            "https://metal-archives.com"
        )
        documentStartScriptHandler = WebViewCompat.addDocumentStartJavaScript(
            webView,
            buildDocumentStartScript(),
            allowedOrigins
        )
    }

    private fun setupSearchControls() {
        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            searchTypes.map { it.first }
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        searchTypeSpinner.adapter = adapter

        findViewById<Button>(R.id.btnGo).setOnClickListener {
            performSearch(searchInput.text.toString())
        }

        searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                performSearch(searchInput.text.toString())
                true
            } else {
                false
            }
        }
    }

    private fun setupLogoInvertToggle() {
        val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        isLogoInverted = prefs.getBoolean(invertLogosKey, false)
        updateLogoInvertButtonUI()

        btnInvertLogo.setOnClickListener {
            isLogoInverted = !isLogoInverted
            prefs.edit().putBoolean(invertLogosKey, isLogoInverted).apply()
            updateLogoInvertButtonUI()
            applyLogoInvertState()
            syncDocumentStartScript()
            val label = if (isLogoInverted) "Logo invert: ON" else "Logo invert: OFF"
            Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateLogoInvertButtonUI() {
        btnInvertLogo.setTextColor(
            Color.parseColor(if (isLogoInverted) "#D4A359" else "#888888")
        )
    }

    private fun applyLogoInvertState() {
        val js = "if (document.documentElement) { document.documentElement.classList.toggle('ma-invert-logos', $isLogoInverted); }"
        webView.evaluateJavascript(js, null)
    }

    private fun setupThemeToggle() {
        val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        useAmoledTheme = prefs.getBoolean(amoledThemeKey, true)
        updateThemeToggleButtonUI()

        btnThemeToggle.setOnClickListener {
            useAmoledTheme = !useAmoledTheme
            prefs.edit().putBoolean(amoledThemeKey, useAmoledTheme).apply()
            updateThemeToggleButtonUI()
            applyViewportMode()
            syncDocumentStartScript()
            if (!useAmoledTheme) {
                revealWebView()
            }
            webView.reload()

            val msg = if (useAmoledTheme) "Theme: Mobile AMOLED" else "Theme: Classic Desktop"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateThemeToggleButtonUI() {
        btnThemeToggle.text = if (useAmoledTheme) "☾" else "MA"
        btnThemeToggle.setTextColor(
            Color.parseColor(if (useAmoledTheme) "#D4A359" else "#888888")
        )
    }

    private fun setupBreadcrumbControls() {
        trailHeader.setOnClickListener {
            isTrailExpanded = !isTrailExpanded
            renderBreadcrumbTrail(scrollToEnd = false)
        }

        btnClearTrail.setOnClickListener {
            trailSteps.clear()
            activeTrailIndex = -1
            pendingTrailJumpIndex = null
            renderBreadcrumbTrail(scrollToEnd = false)
        }
    }

    private fun recordTrailStep(rawUrl: String?, rawTitle: String?) {
        if (rawUrl.isNullOrBlank() || !rawUrl.contains("metal-archives.com")) return

        val cleanUrl = rawUrl.substringBefore("#")

        val (category, accentHex) = when {
            cleanUrl.contains("/bands/") -> "B" to "#D4A359"
            cleanUrl.contains("/albums/") -> "A" to "#C8C8C8"
            cleanUrl.contains("/reviews/") -> "R" to "#9C89B8"
            cleanUrl.contains("/artists/") -> "M" to "#629AA9"
            cleanUrl.contains("/labels/") -> "L" to "#C97B63"
            else -> return
        }

        val jumpIdx = pendingTrailJumpIndex
        pendingTrailJumpIndex = null
        if (jumpIdx != null && jumpIdx in trailSteps.indices && trailSteps[jumpIdx].url == cleanUrl) {
            activeTrailIndex = jumpIdx
            renderBreadcrumbTrail(scrollToEnd = false)
            return
        }

        val existingIdx = trailSteps.indexOfLast { it.url == cleanUrl }
        if (existingIdx >= 0) {
            activeTrailIndex = existingIdx
            renderBreadcrumbTrail(scrollToEnd = false)
            return
        }

        val cleanTitle = (rawTitle ?: "")
            .replace(Regex("\\s*-\\s*Encyclopaedia Metallum.*$"), "")
            .trim()
            .ifBlank {
                cleanUrl.trimEnd('/').substringAfterLast('/').replace("_", " ")
            }

        if (activeTrailIndex in 0 until trailSteps.lastIndex) {
            trailSteps.subList(activeTrailIndex + 1, trailSteps.size).clear()
        }

        trailSteps.add(TrailStep(cleanTitle, cleanUrl, category, accentHex))
        if (trailSteps.size > maxTrailSteps) {
            trailSteps.removeAt(0)
        }
        activeTrailIndex = trailSteps.lastIndex
        renderBreadcrumbTrail(scrollToEnd = true)
    }

    private fun renderBreadcrumbTrail(scrollToEnd: Boolean) {
        if (trailSteps.isEmpty()) {
            trailSection.visibility = View.GONE
            return
        }

        trailSection.visibility = View.VISIBLE
        val currentStep = trailSteps.getOrNull(activeTrailIndex)
        trailSummaryText.text = "Trail (${trailSteps.size}): ${currentStep?.title ?: ""}"
        trailToggleIcon.text = if (isTrailExpanded) "▲" else "▼"
        trailScrollView.visibility = if (isTrailExpanded) View.VISIBLE else View.GONE

        if (!isTrailExpanded) return

        trailContainer.removeAllViews()
        trailSteps.forEachIndexed { index, step ->
            if (index > 0) {
                val sep = TextView(this).apply {
                    text = " › "
                    setTextColor(Color.parseColor("#666666"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                }
                trailContainer.addView(sep)
            }

            val isActive = index == activeTrailIndex
            val pill = TextView(this).apply {
                text = "${step.category} · ${step.title}"
                maxLines = 1
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(
                    if (isActive) Color.parseColor("#FFFFFF") else Color.parseColor("#CCCCCC")
                )
                setPadding(dpToPx(9), dpToPx(4), dpToPx(9), dpToPx(4))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpToPx(14).toFloat()
                    setColor(
                        if (isActive) Color.parseColor("#2A2216") else Color.parseColor("#1A1A1A")
                    )
                    setStroke(
                        dpToPx(1),
                        Color.parseColor(if (isActive) step.accentHex else "#333333")
                    )
                }
                setOnClickListener {
                    if (index != activeTrailIndex) {
                        pendingTrailJumpIndex = index
                        updateCacheMode()
                        webView.loadUrl(step.url)
                    }
                }
            }
            trailContainer.addView(pill)
        }

        if (scrollToEnd) {
            trailScrollView.post {
                trailScrollView.fullScroll(View.FOCUS_RIGHT)
            }
        }
    }

    private fun dpToPx(dp: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun performSearch(rawQuery: String) {
        val query = rawQuery.trim()
        if (query.isEmpty()) return

        hideKeyboard()
        updateCacheMode()
        val typeParam = searchTypes[searchTypeSpinner.selectedItemPosition].second
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://www.metal-archives.com/search?searchString=$encoded&type=$typeParam"
        webView.loadUrl(url)
    }

    private fun isThemeTargetUrl(url: String?): Boolean {
        return url != null && (url.contains("metal-archives.com") || url.startsWith("file://"))
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        webView.setBackgroundColor(Color.parseColor("#0A0A0A"))

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.allowFileAccess = true
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.userAgentString = settings.userAgentString.replace("; wv", "")
        applyViewportMode()
        updateCacheMode()
        syncDocumentStartScript()

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    progressBar.visibility = View.VISIBLE
                    progressBar.progress = newProgress
                } else {
                    progressBar.visibility = View.GONE
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                updateCacheMode()
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (useAmoledTheme && isThemeTargetUrl(url)) {
                    showLoadingCurtain()
                } else {
                    revealWebView()
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                if (useAmoledTheme && isThemeTargetUrl(url)) {
                    injectMobileDarkTheme()
                    scheduleReveal(60L)
                } else {
                    revealWebView()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                swipeRefresh.isRefreshing = false
                if (useAmoledTheme && isThemeTargetUrl(url)) {
                    injectMobileDarkTheme()
                }
                revealWebView()
                recordTrailStep(url, view?.title)
                updateBookmarkButtonState()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    swipeRefresh.isRefreshing = false
                    revealWebView()
                }
            }
        }

        swipeRefresh.setOnRefreshListener {
            updateCacheMode()
            webView.reload()
        }
    }

    private fun buildMobileDarkCss(): String {
        return """
            * {
                max-width: 100% !important;
                box-sizing: border-box !important;
            }
            html, body {
                background: #0A0A0A !important;
                background-image: none !important;
                color: #E2E2E2 !important;
                width: 100% !important;
                min-width: 0 !important;
                margin: 0 !important;
                padding: 0 !important;
                overflow-x: hidden !important;
                font-family: -apple-system, Roboto, sans-serif !important;
                font-size: 16px !important;
                line-height: 1.55 !important;
                word-break: normal !important;
                overflow-wrap: normal !important;
                hyphens: none !important;
                -webkit-text-size-adjust: 100% !important;
            }
            .ui-widget, .ui-widget-content, .ui-tabs-panel,
            p, li, dd, dt, .band_comment, #album_tabs_notes {
                font-family: -apple-system, Roboto, sans-serif !important;
                font-size: 16px !important;
                line-height: 1.55 !important;
            }
            #header, #left_col, #footer, .ui-tabs-nav + br {
                display: none !important;
            }
            #wrapper, #content_wrapper, #content_wrapper > div, #right_col,
            #band_content, #album_content, #label_content, #artist_content,
            #review_content, #album_reviews, #band_reviews,
            #album_all, #band_all, #artist_all, #label_all,
            #news, #latest, #upcoming, #search_results {
                width: 100% !important;
                min-width: 0 !important;
                max-width: 100% !important;
                height: auto !important;
                min-height: 0 !important;
                max-height: none !important;
                margin: 0 !important;
                padding: 6px !important;
                background: #0A0A0A !important;
                background-image: none !important;
                float: none !important;
                clear: both !important;
                position: static !important;
                top: auto !important;
                left: auto !important;
                right: auto !important;
                bottom: auto !important;
            }
            h1.band_name, h1.album_name, h2.band_name {
                display: block !important;
                width: 100% !important;
                float: none !important;
                clear: both !important;
                font-size: clamp(22px, 6.5vw, 30px) !important;
                line-height: 1.25 !important;
                margin: 0 0 8px 0 !important;
                padding: 0 !important;
                word-break: normal !important;
                overflow-wrap: normal !important;
                hyphens: none !important;
            }
            .tool_strip, #band_info .tool_strip, #album_info .tool_strip {
                position: static !important;
                float: none !important;
                display: flex !important;
                justify-content: flex-end !important;
                flex-wrap: wrap !important;
                gap: 10px !important;
                width: 100% !important;
                margin: 0 0 6px 0 !important;
                font-size: 13px !important;
            }
            .reviewBox, .album_review_box {
                display: block !important;
                width: 100% !important;
                min-width: 0 !important;
                height: auto !important;
                margin: 0 0 14px 0 !important;
                padding: 14px !important;
                background: #141414 !important;
                background-image: none !important;
                border: 1px solid #262626 !important;
                border-radius: 8px !important;
                float: none !important;
                clear: both !important;
                position: static !important;
            }
            .reviewBox > div, .reviewTitle, .reviewContent {
                width: 100% !important;
                min-width: 0 !important;
                height: auto !important;
                margin: 0 0 8px 0 !important;
                padding: 0 !important;
                background: transparent !important;
                background-image: none !important;
                float: none !important;
                clear: both !important;
                position: static !important;
                text-align: left !important;
            }
            .reviewTitle {
                font-size: 18px !important;
                font-weight: 700 !important;
                color: #D4A359 !important;
                line-height: 1.35 !important;
                word-break: normal !important;
                overflow-wrap: break-word !important;
            }
            .reviewContent {
                font-size: 16.5px !important;
                line-height: 1.65 !important;
                color: #E6E6E6 !important;
                white-space: normal !important;
                word-break: normal !important;
                overflow-wrap: break-word !important;
            }
            #band_sidebar, #album_sidebar, #label_sidebar, #review_sidebar,
            .album_img, .band_img, #cover {
                display: block !important;
                width: 100% !important;
                height: auto !important;
                min-height: 0 !important;
                max-height: none !important;
                float: none !important;
                clear: both !important;
                position: static !important;
                top: auto !important;
                left: auto !important;
                margin: 0 0 12px 0 !important;
                padding: 0 !important;
                text-align: center !important;
                overflow: visible !important;
            }
            #band_info, #album_info, #band_stats, #album_stats, #label_info {
                display: block !important;
                width: 100% !important;
                height: auto !important;
                min-height: 0 !important;
                max-height: none !important;
                float: none !important;
                clear: both !important;
                position: relative !important;
                top: auto !important;
                left: auto !important;
                background: #141414 !important;
                background-image: none !important;
                border: 1px solid #262626 !important;
                border-radius: 8px !important;
                padding: 12px !important;
                margin: 0 0 12px 0 !important;
                overflow: visible !important;
            }
            .ui-tabs, .ui-tabs-panel {
                width: 100% !important;
                height: auto !important;
                min-height: 0 !important;
                max-height: none !important;
                float: none !important;
                clear: both !important;
                position: relative !important;
                top: auto !important;
                left: auto !important;
                background: #141414 !important;
                background-image: none !important;
                border: 1px solid #262626 !important;
                border-radius: 8px !important;
                padding: 10px 8px !important;
                margin: 0 0 10px 0 !important;
                overflow-x: auto !important;
                -webkit-overflow-scrolling: touch !important;
            }
            .ui-tabs-panel .ui-tabs,
            .ui-tabs-panel .ui-tabs-panel {
                background: transparent !important;
                border: none !important;
                padding: 4px 0 !important;
                margin: 0 !important;
            }
            .ui-tabs-hide {
                display: none !important;
            }
            #album_info .float_left, #album_info .float_right,
            #band_stats .float_left, #band_stats .float_right,
            #label_info .float_left, #label_info .float_right,
            #album_info dl, #band_stats dl, #label_info dl {
                float: none !important;
                clear: both !important;
                width: 100% !important;
                height: auto !important;
                margin: 0 0 4px 0 !important;
                padding: 0 !important;
                display: grid !important;
                grid-template-columns: 120px 1fr !important;
                gap: 4px 10px !important;
                align-items: start !important;
            }
            #album_info dt, #album_info dd,
            #band_stats dt, #band_stats dd,
            #label_info dt, #label_info dd {
                float: none !important;
                width: auto !important;
                height: auto !important;
                margin: 0 !important;
                padding: 3px 0 !important;
                position: static !important;
                text-align: left !important;
                font-size: 15.5px !important;
                line-height: 1.45 !important;
                word-break: normal !important;
                overflow-wrap: break-word !important;
            }
            #album_info dt, #band_stats dt, #label_info dt {
                color: #9A9A9A !important;
            }
            #album_info dd, #band_stats dd, #label_info dd {
                color: #EDEDED !important;
            }
            a { color: #D4A359 !important; }
            a:visited { color: #A67F45 !important; }
            .band_name_img img {
                display: block !important;
                margin: 0 auto 8px auto !important;
                max-width: 92% !important;
                height: auto !important;
                filter: drop-shadow(0 0 4px rgba(255,255,255,0.45)) !important;
            }
            html.ma-invert-logos .band_name_img img,
            html.ma-invert-logos #logo img {
                filter: invert(1) hue-rotate(180deg) !important;
            }
            .band_img img, .album_img img, #cover img {
                display: block !important;
                margin: 0 auto !important;
                width: auto !important;
                max-width: 82% !important;
                height: auto !important;
                max-height: 360px !important;
                object-fit: contain !important;
                border-radius: 6px !important;
            }
            #album_tabs, #band_tabs, #artist_tabs, #label_tabs {
                background: #0A0A0A !important;
                border: none !important;
                padding: 0 !important;
            }
            .dataTables_wrapper, .ma-table-wrap {
                width: 100% !important;
                max-width: 100% !important;
                overflow-x: auto !important;
                -webkit-overflow-scrolling: touch !important;
            }
            table, thead, tbody, tfoot, tr, th, td {
                max-width: none !important;
            }
            table {
                display: table !important;
                width: 100% !important;
                table-layout: auto !important;
                background: #111111 !important;
                border-collapse: collapse !important;
            }
            table th, table td {
                padding: 10px 7px !important;
                border-bottom: 1px solid #222222 !important;
                background: transparent !important;
                color: #E6E6E6 !important;
                font-size: 15.5px !important;
                line-height: 1.45 !important;
                white-space: normal !important;
                word-break: normal !important;
                overflow-wrap: normal !important;
                hyphens: none !important;
                vertical-align: top !important;
            }
            table td a, table th a {
                font-size: inherit !important;
                word-break: normal !important;
                overflow-wrap: normal !important;
                hyphens: none !important;
            }
            table.table_lyrics td {
                font-size: 16px !important;
                padding: 11px 6px !important;
            }
            table.table_lyrics td:first-child {
                width: 30px !important;
                min-width: 28px !important;
                padding-right: 4px !important;
                white-space: nowrap !important;
                color: #9A9A9A !important;
            }
            table.table_lyrics td:nth-child(3) {
                width: 1% !important;
                white-space: nowrap !important;
                color: #B8B8B8 !important;
                font-size: 14.5px !important;
            }
            table.table_lyrics td:nth-child(4) {
                width: 1% !important;
                white-space: nowrap !important;
                text-align: right !important;
                font-size: 14px !important;
            }
            table.lineupTable td:first-child {
                width: 38% !important;
                min-width: 105px !important;
            }
            table.discog td:first-child,
            #searchResults td:first-child,
            #artist_list td:first-child {
                min-width: 135px !important;
            }
            table.table_lyrics tr.displayNone td,
            table.table_lyrics .lyrics {
                font-size: 16px !important;
                line-height: 1.65 !important;
                white-space: pre-wrap !important;
                color: #EAEAEA !important;
            }
            .ui-tabs .ui-tabs-nav {
                display: flex !important;
                flex-wrap: wrap !important;
                gap: 6px !important;
                background: #121212 !important;
                background-image: none !important;
                border: none !important;
                padding: 6px !important;
                margin-bottom: 8px !important;
            }
            .ui-tabs .ui-tabs-nav li {
                background: #1E1E1E !important;
                background-image: none !important;
                border: 1px solid #333 !important;
                border-radius: 6px !important;
                float: none !important;
                margin: 0 !important;
            }
            .ui-tabs .ui-tabs-nav li a {
                display: block !important;
                padding: 7px 11px !important;
                font-size: 13.5px !important;
                line-height: 1.2 !important;
                text-decoration: none !important;
                background: transparent !important;
                background-image: none !important;
            }
            .ui-tabs .ui-tabs-nav li.ui-tabs-active,
            .ui-tabs .ui-tabs-nav li.ui-state-active {
                background: #2C2418 !important;
                background-image: none !important;
                border-color: #D4A359 !important;
            }
            .ui-tabs .ui-tabs-nav li.ui-tabs-active a,
            .ui-tabs .ui-tabs-nav li.ui-state-active a {
                color: #F2D091 !important;
                background: transparent !important;
                background-image: none !important;
            }
            .ui-widget-content {
                background: #0A0A0A !important;
                background-image: none !important;
                color: #E2E2E2 !important;
                border: none !important;
            }
        """.trimIndent()
    }

    private fun buildDocumentStartScript(): String {
        val cssLiteral = JSONObject.quote(buildMobileDarkCss())
        return """
            (function() {
                var cssText = $cssLiteral;
                var invertLogos = $isLogoInverted;

                function isCloudflarePage() {
                    var t = (document.title || '').toLowerCase();
                    if (t.indexOf('just a moment') !== -1 || t.indexOf('attention required') !== -1) {
                        return true;
                    }
                    return !!(
                        document.getElementById('challenge-running') ||
                        document.getElementById('challenge-stage') ||
                        document.getElementById('challenge-form') ||
                        document.getElementById('turnstile-wrapper') ||
                        document.querySelector('meta[http-equiv="refresh"][content*="cdn-cgi"]')
                    );
                }

                function applyEarlyTheme() {
                    if (isCloudflarePage()) {
                        var oldStyle = document.getElementById('ma-mobile-amoled');
                        if (oldStyle) oldStyle.remove();
                        return;
                    }
                    var root = document.documentElement;
                    if (!root) return;
                    root.classList.toggle('ma-invert-logos', invertLogos);

                    var target = document.head || root;
                    if (!document.querySelector('meta[name="viewport"]')) {
                        var meta = document.createElement('meta');
                        meta.id = 'ma-mobile-viewport';
                        meta.name = 'viewport';
                        meta.content = 'width=device-width, initial-scale=1.0, maximum-scale=3.0';
                        target.appendChild(meta);
                    }
                    var style = document.getElementById('ma-mobile-amoled');
                    if (!style) {
                        style = document.createElement('style');
                        style.id = 'ma-mobile-amoled';
                        style.textContent = cssText;
                        target.appendChild(style);
                    } else {
                        style.textContent = cssText;
                        if (document.head && style.parentNode !== document.head) {
                            document.head.appendChild(style);
                        }
                    }
                }

                if (document.documentElement) {
                    applyEarlyTheme();
                } else {
                    var obs = new MutationObserver(function() {
                        if (document.documentElement) {
                            applyEarlyTheme();
                            if (document.head) {
                                obs.disconnect();
                            }
                        }
                    });
                    obs.observe(document, { childList: true, subtree: true });
                }

                document.addEventListener('DOMContentLoaded', function() {
                    applyEarlyTheme();
                    var style = document.getElementById('ma-mobile-amoled');
                    if (style && document.head) {
                        document.head.appendChild(style);
                    }
                });
            })();
        """.trimIndent()
    }

    private fun injectMobileDarkTheme() {
        val cssLiteral = JSONObject.quote(buildMobileDarkCss())
        val js = """
            (function() {
                var t = (document.title || '').toLowerCase();
                var isCf = t.indexOf('just a moment') !== -1 ||
                    t.indexOf('attention required') !== -1 ||
                    !!(
                        document.getElementById('challenge-running') ||
                        document.getElementById('challenge-stage') ||
                        document.getElementById('challenge-form') ||
                        document.getElementById('turnstile-wrapper') ||
                        document.querySelector('meta[http-equiv="refresh"][content*="cdn-cgi"]')
                    );
                if (isCf) {
                    var oldStyle = document.getElementById('ma-mobile-amoled');
                    if (oldStyle) oldStyle.remove();
                    return;
                }

                var cssText = $cssLiteral;
                var target = document.head || document.documentElement;
                if (!target) return;

                if (!document.querySelector('meta[name="viewport"]')) {
                    var meta = document.createElement('meta');
                    meta.id = 'ma-mobile-viewport';
                    meta.name = 'viewport';
                    meta.content = 'width=device-width, initial-scale=1.0, maximum-scale=3.0';
                    target.appendChild(meta);
                }

                var style = document.getElementById('ma-mobile-amoled');
                if (!style) {
                    style = document.createElement('style');
                    style.id = 'ma-mobile-amoled';
                    style.textContent = cssText;
                    target.appendChild(style);
                } else {
                    style.textContent = cssText;
                    target.appendChild(style);
                }

                function wrapLooseTables() {
                    var tables = document.querySelectorAll('table');
                    for (var i = 0; i < tables.length; i++) {
                        var tbl = tables[i];
                        var parent = tbl.parentElement;
                        if (parent && !parent.classList.contains('ma-table-wrap') && !tbl.closest('.dataTables_wrapper')) {
                            var wrap = document.createElement('div');
                            wrap.className = 'ma-table-wrap';
                            parent.insertBefore(wrap, tbl);
                            wrap.appendChild(tbl);
                        }
                    }
                }
                wrapLooseTables();

                if (!window.__maTabHelperAttached) {
                    window.__maTabHelperAttached = true;
                    document.addEventListener('click', function(ev) {
                        var li = ev.target.closest('.ui-tabs-nav li');
                        if (!li) return;
                        var link = li.querySelector('a');
                        if (!link) return;
                        var tabsRoot = li.closest('.ui-tabs');
                        if (!tabsRoot) return;

                        var rawHref = link.getAttribute('href') || '';
                        var navUl = li.parentElement;

                        setTimeout(function() {
                            var targetPanel = null;
                            var isHashTab = rawHref.indexOf('#') === 0 && rawHref.length > 1;
                            if (isHashTab) {
                                targetPanel = document.getElementById(rawHref.substring(1));
                            } else {
                                var panelId = li.getAttribute('aria-controls') || link.getAttribute('aria-controls');
                                if (panelId) {
                                    targetPanel = document.getElementById(panelId);
                                }
                            }
                            if (!targetPanel) return;

                            if (navUl) {
                                var siblings = navUl.children;
                                for (var i = 0; i < siblings.length; i++) {
                                    siblings[i].classList.remove('ui-tabs-active', 'ui-state-active', 'ui-tabs-selected');
                                }
                                li.classList.add('ui-tabs-active', 'ui-state-active');
                            }

                            var allPanels = tabsRoot.querySelectorAll('.ui-tabs-panel');
                            for (var j = 0; j < allPanels.length; j++) {
                                var p = allPanels[j];
                                if (p.closest('.ui-tabs') === tabsRoot && p !== targetPanel) {
                                    p.classList.add('ui-tabs-hide');
                                    p.style.display = 'none';
                                    p.setAttribute('aria-hidden', 'true');
                                }
                            }

                            targetPanel.classList.remove('ui-tabs-hide');
                            targetPanel.style.display = 'block';
                            targetPanel.setAttribute('aria-hidden', 'false');

                            if (!isHashTab && rawHref.indexOf('http') === 0 && targetPanel.textContent.trim().length === 0) {
                                targetPanel.innerHTML = '<div style="padding:12px;color:#9A9A9A;">Loading...</div>';
                                fetch(rawHref, { credentials: 'same-origin' })
                                    .then(function(r) { return r.text(); })
                                    .then(function(html) {
                                        targetPanel.innerHTML = html;
                                        wrapLooseTables();
                                    })
                                    .catch(function() {
                                        targetPanel.innerHTML = '<div style="padding:12px;color:#C97B63;">Could not load tab content.</div>';
                                    });
                            } else {
                                wrapLooseTables();
                            }
                        }, 120);
                    }, false);
                }
            })();
        """.trimIndent()

        webView.evaluateJavascript(js, null)
        applyLogoInvertState()
    }

    private fun setupBottomBar() {
        findViewById<Button>(R.id.btnRandom).setOnClickListener {
            updateCacheMode()
            webView.loadUrl("https://www.metal-archives.com/band/random")
        }

        btnBookmark.setOnClickListener {
            toggleCurrentBookmark()
        }

        findViewById<Button>(R.id.btnSavedList).setOnClickListener {
            showBookmarksDialog()
        }

        findViewById<Button>(R.id.btnBandcamp).setOnClickListener {
            openAudioLookup("bandcamp")
        }

        findViewById<Button>(R.id.btnYouTube).setOnClickListener {
            openAudioLookup("youtube")
        }

        findViewById<Button>(R.id.btnSpotify).setOnClickListener {
            openAudioLookup("spotify")
        }
    }

    private fun openAudioLookup(target: String) {
        val js = """
            (function() {
                var band = document.querySelector('h1.band_name a, h1.band_name, h2.band_name a, h2.band_name');
                var album = document.querySelector('h1.album_name a, h1.album_name');
                var parts = [];
                if (band && band.innerText) parts.push(band.innerText.trim());
                if (album && album.innerText) parts.push(album.innerText.trim());
                if (parts.length > 0) return parts.join(' ');
                return document.title.replace(/\s*-\s*Encyclopaedia Metallum.*$/i, '').trim();
            })();
        """.trimIndent()

        webView.evaluateJavascript(js) { rawResult ->
            val cleaned = rawResult
                ?.trim()
                ?.removeSurrounding("\"")
                ?.replace("\\\"", "\"")
                ?.replace("\\u003C", "<")
                ?.trim()
                .orEmpty()

            val query = cleaned.ifBlank { searchInput.text.toString().trim() }
            if (query.isBlank()) {
                Toast.makeText(this, "Open a band or album page first", Toast.LENGTH_SHORT).show()
                return@evaluateJavascript
            }

            val encoded = URLEncoder.encode(query, "UTF-8")
            val targetUrl = when (target) {
                "bandcamp" -> "https://bandcamp.com/search?q=$encoded"
                "spotify" -> "https://open.spotify.com/search/${Uri.encode(query)}"
                else -> "https://www.youtube.com/results?search_query=$encoded"
            }
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
        }
    }

    private fun getBookmarks(): MutableList<SavedPage> {
        val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val jsonStr = prefs.getString(bookmarksKey, "[]") ?: "[]"
        val arr = JSONArray(jsonStr)
        val list = mutableListOf<SavedPage>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            list.add(
                SavedPage(
                    title = obj.getString("title"),
                    url = obj.getString("url"),
                    archivePath = obj.optString("archivePath").ifBlank { null }
                )
            )
        }
        return list
    }

    private fun saveBookmarks(list: List<SavedPage>) {
        val arr = JSONArray()
        list.forEach { item ->
            arr.put(
                JSONObject()
                    .put("title", item.title)
                    .put("url", item.url)
                    .put("archivePath", item.archivePath ?: "")
            )
        }
        getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .edit()
            .putString(bookmarksKey, arr.toString())
            .apply()
    }

    private fun toggleCurrentBookmark() {
        val url = webView.url ?: return
        if (url.startsWith("file://")) {
            Toast.makeText(this, "Viewing offline snapshot", Toast.LENGTH_SHORT).show()
            return
        }

        val rawTitle = webView.title ?: url
        val cleanTitle = rawTitle.replace(Regex("\\s*-\\s*Encyclopaedia Metallum.*$"), "").trim()
            .ifBlank { url }

        val list = getBookmarks()
        val existingIdx = list.indexOfFirst { it.url == url }

        if (existingIdx >= 0) {
            list[existingIdx].archivePath?.let { path -> File(path).delete() }
            list.removeAt(existingIdx)
            saveBookmarks(list)
            Toast.makeText(this, "Removed bookmark & offline copy", Toast.LENGTH_SHORT).show()
            updateBookmarkButtonState()
        } else {
            val safeFileName = "page_${url.hashCode().toUInt()}.mht"
            val archiveFile = File(offlineDir, safeFileName)

            webView.saveWebArchive(archiveFile.absolutePath, false) { savedPath ->
                val updatedList = getBookmarks()
                updatedList.removeAll { it.url == url }
                updatedList.add(0, SavedPage(cleanTitle, url, savedPath))
                saveBookmarks(updatedList)

                val msg = if (savedPath != null) {
                    "Saved offline: $cleanTitle"
                } else {
                    "Bookmarked (online only): $cleanTitle"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                updateBookmarkButtonState()
            }
        }
    }

    private fun updateBookmarkButtonState() {
        val url = webView.url ?: return
        val isSaved = url.startsWith("file://") || getBookmarks().any { it.url == url }
        btnBookmark.text = if (isSaved) "★ Saved" else "☆ Save"
    }

    private fun showBookmarksDialog() {
        val list = getBookmarks()
        if (list.isEmpty()) {
            Toast.makeText(this, "No bookmarks yet", Toast.LENGTH_SHORT).show()
            return
        }

        val online = isOnline()
        val labels = list.map { page ->
            val hasOffline = page.archivePath != null && File(page.archivePath).exists()
            if (hasOffline) "${page.title}  [Offline Ready]" else page.title
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(if (online) "Saved Pages" else "Saved Pages (Offline Mode)")
            .setItems(labels) { _, which ->
                showBookmarkActionsDialog(list[which])
            }
            .setNeutralButton("Clear All") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("Clear all bookmarks?")
                    .setMessage("This removes all saved pages and their offline snapshots.")
                    .setPositiveButton("Clear All") { _, _ ->
                        list.forEach { it.archivePath?.let { path -> File(path).delete() } }
                        saveBookmarks(emptyList())
                        updateBookmarkButtonState()
                        Toast.makeText(this, "Cleared all bookmarks", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showBookmarkActionsDialog(page: SavedPage) {
        val archiveFile = page.archivePath?.let { File(it) }
        val hasOffline = archiveFile != null && archiveFile.exists()

        val actions = mutableListOf<String>()
        if (hasOffline) {
            actions.add("Open Offline Snapshot")
        }
        actions.add("Open Live Page")
        actions.add("Delete Bookmark")

        AlertDialog.Builder(this)
            .setTitle(page.title)
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    "Open Offline Snapshot" -> {
                        if (archiveFile != null && archiveFile.exists()) {
                            webView.loadUrl(Uri.fromFile(archiveFile).toString())
                        } else {
                            Toast.makeText(this, "Offline snapshot not found", Toast.LENGTH_SHORT).show()
                        }
                    }
                    "Open Live Page" -> {
                        updateCacheMode()
                        webView.loadUrl(page.url)
                    }
                    "Delete Bookmark" -> {
                        archiveFile?.delete()
                        val updated = getBookmarks().filterNot { it.url == page.url }
                        saveBookmarks(updated)
                        updateBookmarkButtonState()
                        Toast.makeText(this, "Deleted: ${page.title}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Back") { _, _ ->
                showBookmarksDialog()
            }
            .show()
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(searchInput.windowToken, 0)
    }
}
