package com.astetris.nivalis

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var containerBrowser: View
    private lateinit var containerQueue: View
    private lateinit var containerFiles: View
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var bottomNav: BottomNavigationView

    private lateinit var webView: WebView
    private lateinit var etUrl: EditText
    private lateinit var progressBarWeb: ProgressBar
    private lateinit var fabDownload: ExtendedFloatingActionButton

    private lateinit var rvQueue: RecyclerView
    private lateinit var tvQueueEmpty: TextView
    private lateinit var queueAdapter: QueueAdapter

    private lateinit var rvFiles: RecyclerView
    private lateinit var tvFilesEmpty: TextView
    private lateinit var tvCurrentPath: TextView
    private lateinit var fileAdapter: FileAdapter

    private var currentDir: File = File("")
    @Volatile
    private var currentPageTitle: String = "nivalis_media"
    @Volatile
    private var currentUserAgent: String = ""

    private val bridgeScriptText: String by lazy {
        try {
            assets.open("nivalis_media_bridge.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            ""
        }
    }

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        currentDir = FileManagerHelper.getRootDir(this)
        requestNotificationPermissionIfNeeded()

        bindViews()
        setupWebView()
        setupQueueTab()
        setupFilesTab()
        setupBottomNav()
        setupBackNavigation()
        observeStates()
        initYtdlpInBackground()

        if (!handleSharedIntent(intent)) {
            webView.loadUrl("https://www.google.com")
        }
    }

    private fun initYtdlpInBackground() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                YtdlpEngine.ensureInitialized(applicationContext)
                YtdlpEngine.updateIfNeeded(applicationContext, force = false)
            } catch (_: Exception) {
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSharedIntent(intent)
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onStop() {
        super.onStop()
        CookieManager.getInstance().flush()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun bindViews() {
        containerBrowser = findViewById(R.id.containerBrowser)
        containerQueue = findViewById(R.id.containerQueue)
        containerFiles = findViewById(R.id.containerFiles)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)
        bottomNav = findViewById(R.id.bottomNav)

        webView = findViewById(R.id.webView)
        etUrl = findViewById(R.id.etUrl)
        progressBarWeb = findViewById(R.id.progressBarWeb)
        fabDownload = findViewById(R.id.fabDownload)

        rvQueue = findViewById(R.id.rvQueue)
        tvQueueEmpty = findViewById(R.id.tvQueueEmpty)

        rvFiles = findViewById(R.id.rvFiles)
        tvFilesEmpty = findViewById(R.id.tvFilesEmpty)
        tvCurrentPath = findViewById(R.id.tvCurrentPath)

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener {
            if (webView.canGoBack()) webView.goBack()
        }
        findViewById<ImageButton>(R.id.btnForward).setOnClickListener {
            if (webView.canGoForward()) webView.goForward()
        }
        findViewById<ImageButton>(R.id.btnRefresh).setOnClickListener {
            webView.reload()
        }
        etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                loadUserInput(etUrl.text.toString())
                true
            } else {
                false
            }
        }

        fabDownload.text = "保存"
        fabDownload.alpha = 1.0f
        fabDownload.setOnClickListener {
            showDownloadActionMenu()
        }
        fabDownload.setOnLongClickListener {
            showDirectUrlInputDialog()
            true
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.setSupportMultipleWindows(true)

        val cleanUa = settings.userAgentString
            .replace("; wv", "")
            .replace(Regex("""Version/\d+\.\d+\s*"""), "")
        settings.userAgentString = cleanUa
        currentUserAgent = cleanUa

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.addJavascriptInterface(MediaJsBridge(), "NivalisBridge")

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBarWeb.visibility = if (newProgress < 100) View.VISIBLE else View.GONE
                progressBarWeb.progress = newProgress
                if (newProgress >= 80) {
                    injectMediaScannerJs()
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!title.isNullOrBlank()) currentPageTitle = title
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                openPopupWebView(transport, resultMsg)
                return true
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                fullscreenContainer.addView(view)
                fullscreenContainer.visibility = View.VISIBLE
            }

            override fun onHideCustomView() {
                closeFullscreenVideo()
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val scheme = request?.url?.scheme?.lowercase()
                return scheme != "http" && scheme != "https"
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!url.isNullOrBlank()) etUrl.setText(url)
                DownloadStateHolder.clearDetectedMedia()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!url.isNullOrBlank()) etUrl.setText(url)
                CookieManager.getInstance().flush()
                injectMediaScannerJs()
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (!url.isNullOrBlank()) etUrl.setText(url)
                injectMediaScannerJs()
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val req = request ?: return null
                val url = req.url.toString()
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    return super.shouldInterceptRequest(view, request)
                }

                val mediaType = MediaUrlResolver.detectMediaType(url)
                if (mediaType != null) {
                    val headers = req.requestHeaders.toMutableMap()
                    if (!headers.containsKey("User-Agent") && currentUserAgent.isNotBlank()) {
                        headers["User-Agent"] = currentUserAgent
                    }
                    val cookie = CookieManager.getInstance().getCookie(url)
                    DownloadStateHolder.addDetectedMedia(
                        DetectedMedia(
                            url = url,
                            type = mediaType,
                            titleHint = currentPageTitle,
                            headers = headers,
                            cookie = cookie
                        )
                    )
                }
                return super.shouldInterceptRequest(view, request)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openPopupWebView(transport: WebView.WebViewTransport, resultMsg: Message) {
        val dialog = Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar)
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val closeBtn = Button(this).apply {
            text = "認証ウィンドウを閉じる"
            setOnClickListener { dialog.dismiss() }
        }

        val popupWebView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.userAgentString = currentUserAgent
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.setSupportMultipleWindows(false)
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(popupWebView, true)

        popupWebView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
            }
        }

        popupWebView.webChromeClient = object : WebChromeClient() {
            override fun onCloseWindow(window: WebView?) {
                CookieManager.getInstance().flush()
                if (dialog.isShowing) dialog.dismiss()
            }
        }

        rootLayout.addView(closeBtn)
        rootLayout.addView(popupWebView)
        dialog.setContentView(rootLayout)

        dialog.setOnDismissListener {
            CookieManager.getInstance().flush()
            popupWebView.destroy()
        }

        dialog.show()
        transport.webView = popupWebView
        resultMsg.sendToTarget()
    }

    private fun injectMediaScannerJs() {
        val script = bridgeScriptText
        if (script.isNotBlank()) {
            webView.evaluateJavascript(script, null)
        }
    }

    inner class MediaJsBridge {
        @JavascriptInterface
        fun onMediaDetected(payloadJson: String) {
            try {
                val obj = JSONObject(payloadJson)
                val url = obj.optString("url", "").trim()
                if (url.isEmpty() || MediaUrlResolver.isAdUrl(url)) return

                val mimeType = obj.optString("mimeType", "")
                val durationSec = obj.optInt("durationSec", -1)
                val title = obj.optString("title", "")
                val pageUrl = obj.optString("pageUrl", "")

                val mediaType = MediaUrlResolver.detectMediaType(url, mimeType) ?: MediaType.MP4
                val cookie = CookieManager.getInstance().getCookie(url)
                val headers = mutableMapOf<String, String>()
                if (pageUrl.isNotBlank()) headers["Referer"] = pageUrl
                if (currentUserAgent.isNotBlank()) headers["User-Agent"] = currentUserAgent

                DownloadStateHolder.addDetectedMedia(
                    DetectedMedia(
                        url = url,
                        type = mediaType,
                        titleHint = title.ifBlank { currentPageTitle },
                        headers = headers,
                        cookie = cookie,
                        mimeType = mimeType,
                        durationSec = durationSec
                    )
                )
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun onMediaFound(url: String, title: String, pageUrl: String) {
            if (url.isBlank() || MediaUrlResolver.isAdUrl(url)) return
            val mediaType = MediaUrlResolver.detectMediaType(url) ?: MediaType.MP4
            val cookie = CookieManager.getInstance().getCookie(url)
            val headers = mutableMapOf<String, String>()
            if (pageUrl.isNotBlank()) headers["Referer"] = pageUrl
            if (currentUserAgent.isNotBlank()) headers["User-Agent"] = currentUserAgent
            DownloadStateHolder.addDetectedMedia(
                DetectedMedia(
                    url = url,
                    type = mediaType,
                    titleHint = title.ifBlank { currentPageTitle },
                    headers = headers,
                    cookie = cookie
                )
            )
        }
    }

    private fun loadUserInput(raw: String) {
        val input = raw.trim()
        if (input.isEmpty()) return
        val targetUrl = when {
            input.startsWith("http://") || input.startsWith("https://") -> input
            input.contains(".") && !input.contains(" ") -> "https://$input"
            else -> "https://www.google.com/search?q=${URLEncoder.encode(input, "UTF-8")}"
        }
        webView.loadUrl(targetUrl)
    }

    private fun handleSharedIntent(intent: Intent?): Boolean {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return false
            val urlRegex = Regex("""https?://\S+""")
            val url = urlRegex.find(sharedText)?.value ?: sharedText
            bottomNav.selectedItemId = R.id.nav_browser
            loadUserInput(url)
            return true
        }
        return false
    }

    private fun showDownloadActionMenu() {
        val pageUrl = webView.url ?: etUrl.text.toString().trim()
        val detectedCount = DownloadStateHolder.detectedMedia.value.size
        val options = mutableListOf(
            "このページを MP4動画 で保存",
            "このページを MP3音声 で保存",
            "このページを M4A音声 で保存",
            "URLを直接入力して保存",
            "エンジン(yt-dlp)を最新に更新"
        )
        if (detectedCount > 0) {
            options.add("直接検知したメディア一覧を見る (${detectedCount}件)")
        }

        AlertDialog.Builder(this)
            .setTitle(currentPageTitle.ifBlank { "ダウンロード形式を選択" })
            .setItems(options.toTypedArray()) { _, which ->
                when (which) {
                    0 -> startPageYtdlpDownload(pageUrl, OutputFormat.ORIGINAL)
                    1 -> startPageYtdlpDownload(pageUrl, OutputFormat.MP3_AUDIO)
                    2 -> startPageYtdlpDownload(pageUrl, OutputFormat.M4A_AUDIO)
                    3 -> showDirectUrlInputDialog()
                    4 -> runManualEngineUpdate()
                    5 -> showDetectedMediaSheet()
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun startPageYtdlpDownload(url: String, format: OutputFormat) {
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) {
            Toast.makeText(this, "保存できるページを開いてください", Toast.LENGTH_SHORT).show()
            return
        }
        val media = DetectedMedia(
            url = cleanUrl,
            type = MediaType.PAGE_YTDLP,
            titleHint = currentPageTitle.ifBlank { "nivalis_media" },
            headers = emptyMap(),
            cookie = CookieManager.getInstance().getCookie(cleanUrl)
        )
        showConfirmDownloadDialog(media, format)
    }

    private fun runManualEngineUpdate() {
        Toast.makeText(this, "yt-dlp を更新確認中...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch(Dispatchers.IO) {
            val resultMsg = try {
                YtdlpEngine.updateIfNeeded(applicationContext, force = true)
            } catch (e: Exception) {
                "更新失敗: ${e.message ?: "ネットワークを確認してください"}"
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(this@MainActivity, resultMsg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showDetectedMediaSheet() {
        val items = DownloadStateHolder.detectedMedia.value
        if (items.isEmpty()) {
            Toast.makeText(this, "直接検知されたメディアはありません", Toast.LENGTH_SHORT).show()
            return
        }

        val dialog = BottomSheetDialog(this)
        val view = LayoutInflater.from(this).inflate(R.layout.bottom_sheet_detected, null)
        view.findViewById<TextView>(R.id.tvSheetTitle).text = "検知したメディア (${items.size}件)"
        val rv = view.findViewById<RecyclerView>(R.id.rvDetected)
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = DetectedAdapter(items) { media, format ->
            dialog.dismiss()
            if (format == OutputFormat.M4A_AUDIO) {
                showAudioFormatChoiceDialog(media)
            } else {
                showConfirmDownloadDialog(media, format)
            }
        }
        dialog.setContentView(view)
        dialog.show()
    }

    private fun showAudioFormatChoiceDialog(media: DetectedMedia) {
        val options = arrayOf("MP3 で保存 (高音質)", "M4A で保存 (高音質)")
        AlertDialog.Builder(this)
            .setTitle("音声の保存形式を選択")
            .setItems(options) { _, which ->
                val format = if (which == 0) OutputFormat.MP3_AUDIO else OutputFormat.M4A_AUDIO
                showConfirmDownloadDialog(media, format)
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showDirectUrlInputDialog() {
        val input = EditText(this).apply {
            hint = "https://..."
        }
        AlertDialog.Builder(this)
            .setTitle("URLを直接入力して保存")
            .setView(input)
            .setPositiveButton("MP3音声") { _, _ ->
                startPageYtdlpDownload(input.text.toString(), OutputFormat.MP3_AUDIO)
            }
            .setNeutralButton("MP4動画") { _, _ ->
                startPageYtdlpDownload(input.text.toString(), OutputFormat.ORIGINAL)
            }
            .setNegativeButton("M4A音声") { _, _ ->
                startPageYtdlpDownload(input.text.toString(), OutputFormat.M4A_AUDIO)
            }
            .show()
    }

    private fun showConfirmDownloadDialog(media: DetectedMedia, format: OutputFormat) {
        val editText = EditText(this).apply {
            setText(FileManagerHelper.sanitizeFileName(media.titleHint))
        }
        val relFolder = currentDir.relativeTo(FileManagerHelper.getRootDir(this)).path
        val folderLabel = if (relFolder.isBlank()) "/Nivalis" else "/Nivalis/$relFolder"

        AlertDialog.Builder(this)
            .setTitle("${format.label} として保存")
            .setMessage("アプリ内保存先: $folderLabel\n※完了後、端末の Music/Nivalis または Movies/Nivalis にも自動保存されます")
            .setView(editText)
            .setPositiveButton("ダウンロード開始") { _, _ ->
                val name = editText.text.toString().ifBlank { "nivalis_media" }
                val task = DownloadTask(
                    media = media,
                    outputFormat = format,
                    fileName = name,
                    targetDir = currentDir
                )
                DownloadStateHolder.addTask(task)
                DownloadService.startTask(this, task.id)
                Toast.makeText(this, "キューに追加しました", Toast.LENGTH_SHORT).show()
                bottomNav.selectedItemId = R.id.nav_queue
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun setupQueueTab() {
        queueAdapter = QueueAdapter(
            onCancelOrRemove = { task ->
                if (task.status == DownloadStatus.DOWNLOADING ||
                    task.status == DownloadStatus.QUEUED ||
                    task.status == DownloadStatus.CONVERTING
                ) {
                    DownloadService.cancelTask(this, task.id)
                } else {
                    DownloadStateHolder.removeTask(task.id)
                }
            }
        )
        rvQueue.layoutManager = LinearLayoutManager(this)
        rvQueue.adapter = queueAdapter
    }

    private fun setupFilesTab() {
        fileAdapter = FileAdapter(
            onClick = { file ->
                if (file.isDirectory) {
                    currentDir = file
                    refreshFileList()
                } else {
                    FileManagerHelper.openWithExternalPlayer(this, file)
                }
            },
            onMore = { file -> showFileOptionsDialog(file) }
        )
        rvFiles.layoutManager = LinearLayoutManager(this)
        rvFiles.adapter = fileAdapter

        findViewById<Button>(R.id.btnFolderUp).setOnClickListener {
            val root = FileManagerHelper.getRootDir(this)
            if (currentDir.absolutePath != root.absolutePath && currentDir.parentFile != null) {
                currentDir = currentDir.parentFile!!
                refreshFileList()
            }
        }

        findViewById<Button>(R.id.btnNewFolder).setOnClickListener {
            val input = EditText(this).apply { hint = "フォルダ名" }
            AlertDialog.Builder(this)
                .setTitle("新規フォルダ作成")
                .setView(input)
                .setPositiveButton("作成") { _, _ ->
                    val name = FileManagerHelper.sanitizeFileName(input.text.toString())
                    val newDir = File(currentDir, name)
                    if (newDir.mkdirs()) {
                        refreshFileList()
                    } else {
                        Toast.makeText(this, "フォルダを作成できませんでした", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }

        refreshFileList()
    }

    private fun refreshFileList() {
        val root = FileManagerHelper.getRootDir(this)
        val rel = currentDir.relativeTo(root).path
        tvCurrentPath.text = if (rel.isBlank()) "/Nivalis" else "/Nivalis/$rel"

        val entries = currentDir.listFiles()
            ?.sortedWith(compareBy<File> { !it.isDirectory }.thenByDescending { it.lastModified() })
            ?: emptyList()

        tvFilesEmpty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        fileAdapter.submitList(entries)
    }

    private fun showFileOptionsDialog(file: File) {
        val options = if (file.isDirectory) {
            arrayOf("名前を変更", "フォルダを削除")
        } else {
            arrayOf("外部プレイヤーで再生", "他アプリへ共有", "端末のMovies/Musicへ書き出し", "名前を変更", "削除")
        }

        AlertDialog.Builder(this)
            .setTitle(file.name)
            .setItems(options) { _, which ->
                if (file.isDirectory) {
                    when (which) {
                        0 -> showRenameDialog(file)
                        1 -> {
                            file.deleteRecursively()
                            refreshFileList()
                        }
                    }
                } else {
                    when (which) {
                        0 -> FileManagerHelper.openWithExternalPlayer(this, file)
                        1 -> FileManagerHelper.shareFile(this, file)
                        2 -> {
                            val ok = FileManagerHelper.exportToMediaStore(this, file)
                            Toast.makeText(
                                this,
                                if (ok) "端末のメディアフォルダへ書き出しました" else "書き出しに失敗しました",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        3 -> showRenameDialog(file)
                        4 -> {
                            file.delete()
                            refreshFileList()
                        }
                    }
                }
            }
            .show()
    }

    private fun showRenameDialog(file: File) {
        val input = EditText(this).apply { setText(file.name) }
        AlertDialog.Builder(this)
            .setTitle("名前の変更")
            .setView(input)
            .setPositiveButton("変更") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) {
                    val dest = File(file.parentFile, newName)
                    if (file.renameTo(dest)) {
                        refreshFileList()
                    } else {
                        Toast.makeText(this, "名前を変更できませんでした", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun setupBottomNav() {
        bottomNav.setOnItemSelectedListener { item ->
            containerBrowser.visibility = if (item.itemId == R.id.nav_browser) View.VISIBLE else View.GONE
            containerQueue.visibility = if (item.itemId == R.id.nav_queue) View.VISIBLE else View.GONE
            containerFiles.visibility = if (item.itemId == R.id.nav_files) View.VISIBLE else View.GONE
            if (item.itemId == R.id.nav_files) refreshFileList()
            true
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customView != null) {
                    closeFullscreenVideo()
                    return
                }
                if (containerBrowser.visibility == View.VISIBLE && webView.canGoBack()) {
                    webView.goBack()
                    return
                }
                val root = FileManagerHelper.getRootDir(this@MainActivity)
                if (containerFiles.visibility == View.VISIBLE &&
                    currentDir.absolutePath != root.absolutePath &&
                    currentDir.parentFile != null
                ) {
                    currentDir = currentDir.parentFile!!
                    refreshFileList()
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
    }

    private fun closeFullscreenVideo() {
        customView?.let { fullscreenContainer.removeView(it) }
        customView = null
        fullscreenContainer.visibility = View.GONE
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
    }

    private fun observeStates() {
        lifecycleScope.launch {
            DownloadStateHolder.detectedMedia.collect { list ->
                fabDownload.text = if (list.isEmpty()) "このページを保存" else "保存 (検知:${list.size})"
                fabDownload.alpha = 1.0f
            }
        }
        lifecycleScope.launch {
            DownloadStateHolder.tasks.collect { tasks ->
                tvQueueEmpty.visibility = if (tasks.isEmpty()) View.VISIBLE else View.GONE
                queueAdapter.submitList(tasks)
                if (containerFiles.visibility == View.VISIBLE) {
                    refreshFileList()
                }
            }
        }
    }

    class DetectedAdapter(
        private val items: List<DetectedMedia>,
        private val onSelect: (DetectedMedia, OutputFormat) -> Unit
    ) : RecyclerView.Adapter<DetectedAdapter.VH>() {
        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvTitle: TextView = v.findViewById(R.id.tvMediaTitle)
            val tvMeta: TextView = v.findViewById(R.id.tvMediaMeta)
            val tvUrl: TextView = v.findViewById(R.id.tvMediaUrl)
            val btnVideo: Button = v.findViewById(R.id.btnDownloadVideo)
            val btnM4a: Button = v.findViewById(R.id.btnDownloadM4a)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_detected_media, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tvTitle.text = item.titleHint
            val durationText = if (item.durationSec > 0) {
                val mins = item.durationSec / 60
                val secs = item.durationSec % 60
                String.format(Locale.US, " ・ %d:%02d", mins, secs)
            } else {
                ""
            }
            holder.tvMeta.text = item.type.label + durationText
            holder.tvUrl.text = item.url
            holder.btnVideo.setOnClickListener { onSelect(item, OutputFormat.ORIGINAL) }
            holder.btnM4a.text = "MP3/M4A"
            holder.btnM4a.setOnClickListener { onSelect(item, OutputFormat.M4A_AUDIO) }
        }

        override fun getItemCount() = items.size
    }

    class QueueAdapter(
        private val onCancelOrRemove: (DownloadTask) -> Unit
    ) : RecyclerView.Adapter<QueueAdapter.VH>() {
        private var items: List<DownloadTask> = emptyList()

        fun submitList(newItems: List<DownloadTask>) {
            items = newItems
            notifyDataSetChanged()
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvName: TextView = v.findViewById(R.id.tvTaskName)
            val tvStatus: TextView = v.findViewById(R.id.tvTaskStatus)
            val pb: ProgressBar = v.findViewById(R.id.pbTask)
            val btnCancel: Button = v.findViewById(R.id.btnTaskCancel)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_download_task, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val task = items[position]
            holder.tvName.text = "${task.fileName} [${task.outputFormat.label}]"
            holder.tvStatus.text = task.message
            holder.pb.progress = task.progress
            val active = task.status == DownloadStatus.DOWNLOADING ||
                task.status == DownloadStatus.QUEUED ||
                task.status == DownloadStatus.CONVERTING
            holder.btnCancel.text = if (active) "中止" else "消去"
            holder.btnCancel.setOnClickListener { onCancelOrRemove(task) }
        }

        override fun getItemCount() = items.size
    }

    class FileAdapter(
        private val onClick: (File) -> Unit,
        private val onMore: (File) -> Unit
    ) : RecyclerView.Adapter<FileAdapter.VH>() {
        private var items: List<File> = emptyList()

        fun submitList(newItems: List<File>) {
            items = newItems
            notifyDataSetChanged()
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val ivIcon: ImageView = v.findViewById(R.id.ivFileIcon)
            val tvName: TextView = v.findViewById(R.id.tvFileName)
            val tvInfo: TextView = v.findViewById(R.id.tvFileInfo)
            val btnMore: Button = v.findViewById(R.id.btnFileMore)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_file_entry, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val file = items[position]
            holder.tvName.text = file.name
            if (file.isDirectory) {
                holder.ivIcon.setImageResource(R.drawable.ic_folder)
                val count = file.listFiles()?.size ?: 0
                holder.tvInfo.text = "フォルダ ($count 件)"
            } else {
                val ext = file.extension.lowercase()
                val isAudio = ext in setOf("m4a", "mp3", "ogg", "wav", "aac")
                holder.ivIcon.setImageResource(if (isAudio) R.drawable.ic_file_audio else R.drawable.ic_file_video)
                holder.tvInfo.text = "${ext.uppercase()} ・ ${FileManagerHelper.formatSize(file.length())}"
            }
            holder.itemView.setOnClickListener { onClick(file) }
            holder.btnMore.setOnClickListener { onMore(file) }
        }

        override fun getItemCount() = items.size
    }
}
