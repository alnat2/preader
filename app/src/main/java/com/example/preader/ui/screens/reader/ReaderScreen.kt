package com.example.preader.ui.screens.reader

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewFeature
import com.example.preader.data.SettingsRepository
import com.example.preader.domain.ReadingPage
import com.example.preader.domain.SourceType
import com.example.preader.webview.LocalFileResourceHandler
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import java.io.File
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ReaderScreen(
    pageId: String,
    settingsRepository: SettingsRepository,
    onNavigateBack: () -> Unit,
    onDeletePage: (String) -> Unit
) {
    var page by remember(pageId) { mutableStateOf<ReadingPage?>(null) }
    var webViewRef by remember(pageId) { mutableStateOf<CustomWebView?>(null) }
    var restoreRunnableRef by remember(pageId) { mutableStateOf<Runnable?>(null) }
    var pageFinished by remember(pageId) { mutableStateOf(false) }
    var savedHasState by rememberSaveable(pageId) { mutableStateOf(false) }
    var savedRatio by rememberSaveable(pageId) { mutableDoubleStateOf(0.0) }
    var savedProgress by rememberSaveable(pageId) { mutableIntStateOf(0) }
    val isDarkTheme = isSystemInDarkTheme()
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(pageId) {
        settingsRepository.awaitPendingWrites()
        val pages = settingsRepository.pagesFlow.firstOrNull() ?: emptyList()
        val loaded = pages.find { it.id == pageId }
        if (loaded != null && !savedHasState) {
            savedRatio = loaded.positionRatio
            savedProgress = loaded.progressPercent
            savedHasState = true
        }
        page = loaded
    }

    val currentPage = page
    val restoreController = remember(currentPage?.id) {
        currentPage?.let {
            val initialRatio = if (savedHasState) savedRatio else it.positionRatio
            val initialProgress = if (savedHasState) savedProgress else it.progressPercent
            ScrollRestoreController(
                initialRatio = initialRatio,
                initialProgress = initialProgress
            )
        }
    }

    var saveTrigger by remember(currentPage?.id) { mutableIntStateOf(0) }

    fun flushSave() {
        val snapshot = restoreController?.consumePendingSave() ?: return
        savedRatio = snapshot.positionRatio
        savedProgress = snapshot.progressPercent
        settingsRepository.updateProgressAsync(
            pageId = pageId,
            positionRatio = snapshot.positionRatio,
            progressPercent = snapshot.progressPercent
        )
    }

    fun scheduleRestoreIfNeeded() {
        if (!pageFinished) return
        if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val wv = webViewRef ?: return
        val runnable = restoreRunnableRef ?: return
        val controller = restoreController ?: return
        if (!controller.shouldAttemptRestore()) return
        wv.removeCallbacks(runnable)
        wv.post(runnable)
    }

    // Debounced auto-save after scroll settles
    LaunchedEffect(currentPage?.id, saveTrigger) {
        if (currentPage == null || saveTrigger == 0) return@LaunchedEffect
        delay(SAVE_DEBOUNCE_MS)
        flushSave()
    }

    // Pause restore retries in background; resume on foreground; flush saves on pause/stop/dispose.
    DisposableEffect(lifecycleOwner, currentPage?.id) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                    restoreRunnableRef?.let { webViewRef?.removeCallbacks(it) }
                    flushSave()
                }
                Lifecycle.Event.ON_RESUME -> {
                    scheduleRestoreIfNeeded()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            restoreRunnableRef?.let { webViewRef?.removeCallbacks(it) }
            flushSave()
        }
    }

    val isReady = currentPage != null && restoreController != null

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            painter = androidx.compose.ui.res.painterResource(id = com.example.preader.R.drawable.back),
                            contentDescription = "Назад",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                },
                actions = {
                    Row(
                        modifier = Modifier.padding(end = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Reset Button
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(androidx.compose.foundation.shape.CircleShape)
                                .alpha(if (isReady) 1f else 0.5f)
                                .background(MaterialTheme.colorScheme.primaryContainer)
                                .clickable(enabled = isReady) {
                                    val controller = restoreController ?: return@clickable
                                    restoreRunnableRef?.let { webViewRef?.removeCallbacks(it) }
                                    controller.onReset()
                                    savedRatio = 0.0
                                    savedProgress = 0
                                    savedHasState = true
                                    settingsRepository.updateProgressAsync(pageId, 0.0, 0)
                                    webViewRef?.let { wv ->
                                        controller.runProgrammaticScroll { wv.scrollTo(0, 0) }
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                painter = androidx.compose.ui.res.painterResource(id = com.example.preader.R.drawable.reset),
                                contentDescription = "Сбросить",
                                modifier = Modifier.size(24.dp),
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        
                        // Delete Button
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(androidx.compose.foundation.shape.CircleShape)
                                .background(MaterialTheme.colorScheme.errorContainer)
                                .clickable {
                                    onDeletePage(pageId)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                painter = androidx.compose.ui.res.painterResource(id = com.example.preader.R.drawable.delete),
                                contentDescription = "Удалить",
                                modifier = Modifier.size(24.dp),
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        
                        // Open Button removed per user request
                    }
                }
            )
        }
    ) { padding ->
        if (currentPage == null || restoreController == null) {
            // Loading state
            return@Scaffold
        }

        key(currentPage.id) {
            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                factory = { ctx ->
                    val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
                    var activePointerId = MotionEvent.INVALID_POINTER_ID
                    var downX = 0f
                    var downY = 0f

                    CustomWebView(ctx).apply {
                        val webView = this
                        settings.javaScriptEnabled = true
                        settings.allowFileAccess = true

                        val restoreRunnable = object : Runnable {
                            override fun run() {
                                when (val step = restoreController.nextRestoreStep(scrollY, getMaxScrollRange())) {
                                    is ScrollRestoreController.RestoreStep.ScrollTo -> {
                                        restoreController.runProgrammaticScroll {
                                            scrollTo(0, step.targetY)
                                        }
                                        if (!step.finish) {
                                            postDelayed(this, RESTORE_RETRY_DELAY_MS)
                                        }
                                    }
                                    ScrollRestoreController.RestoreStep.Retry -> {
                                        postDelayed(this, RESTORE_RETRY_DELAY_MS)
                                    }
                                    ScrollRestoreController.RestoreStep.Done -> Unit
                                }
                            }
                        }
                        restoreRunnableRef = restoreRunnable

                        fun unlockUserScroll() {
                            if (restoreController.userInteracted || getMaxScrollRange() <= 0) return
                            restoreController.onUserScrollGesture()
                            removeCallbacks(restoreRunnable)
                        }

                        fun handleScrollUpdate(newScrollY: Int) {
                            val isDirty = restoreController.onScrollChanged(newScrollY, getMaxScrollRange())
                            if (restoreController.isPositionRestored || restoreController.userInteracted) {
                                savedRatio = restoreController.currentRatio
                                savedProgress = restoreController.currentProgress
                                savedHasState = true
                            }
                            if (isDirty) {
                                saveTrigger++
                            }
                        }

                        onUserScrollAction = { scrollChangedNow ->
                            unlockUserScroll()
                            if (scrollChangedNow) {
                                handleScrollUpdate(scrollY)
                            }
                        }

                        setOnTouchListener { _, event ->
                            when (event.actionMasked) {
                                MotionEvent.ACTION_DOWN -> {
                                    activePointerId = event.getPointerId(0)
                                    downX = event.x
                                    downY = event.y
                                }
                                MotionEvent.ACTION_POINTER_UP -> {
                                    val liftedIndex = event.actionIndex
                                    if (event.getPointerId(liftedIndex) == activePointerId) {
                                        val newIndex = if (liftedIndex == 0) 1 else 0
                                        if (newIndex < event.pointerCount) {
                                            activePointerId = event.getPointerId(newIndex)
                                            downX = event.getX(newIndex)
                                            downY = event.getY(newIndex)
                                        } else {
                                            activePointerId = MotionEvent.INVALID_POINTER_ID
                                        }
                                    }
                                }
                                MotionEvent.ACTION_MOVE -> {
                                    val pointerIndex = event.findPointerIndex(activePointerId)
                                    if (pointerIndex != -1) {
                                        val dx = abs(event.getX(pointerIndex) - downX)
                                        val dy = abs(event.getY(pointerIndex) - downY)
                                        if (dy > touchSlop && dy > dx) {
                                            unlockUserScroll()
                                        }
                                    }
                                }
                                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                    activePointerId = MotionEvent.INVALID_POINTER_ID
                                }
                            }
                            false
                        }

                        setOnGenericMotionListener { _, event ->
                            if (event.actionMasked == MotionEvent.ACTION_SCROLL &&
                                event.getAxisValue(MotionEvent.AXIS_VSCROLL) != 0f
                            ) {
                                unlockUserScroll()
                            }
                            false
                        }

                        setOnKeyListener { _, keyCode, event ->
                            if (event.action == KeyEvent.ACTION_DOWN && isVerticalScrollKey(keyCode)) {
                                unlockUserScroll()
                            }
                            false
                        }
                        
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                            WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, isDarkTheme)
                        } else if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
                            WebSettingsCompat.setForceDark(
                                settings,
                                if (isDarkTheme) WebSettingsCompat.FORCE_DARK_ON else WebSettingsCompat.FORCE_DARK_OFF
                            )
                        }
                        
                        var assetLoader: WebViewAssetLoader? = null
                        val file = File(currentPage.sourcePath)

                        if (currentPage.sourceType == SourceType.Folder) {
                            assetLoader = WebViewAssetLoader.Builder()
                                .addPathHandler(
                                    "/assets/",
                                    LocalFileResourceHandler(file)
                                )
                                .build()
                        } else {
                            assetLoader = WebViewAssetLoader.Builder()
                                .addPathHandler(
                                    "/local/",
                                    LocalFileResourceHandler(file.parentFile!!)
                                )
                                .build()
                        }

                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView,
                                request: WebResourceRequest
                            ): WebResourceResponse? {
                                val urlStr = request.url.toString()
                                
                                // Force text/html for the main file to prevent raw source code rendering
                                if (currentPage.sourceType == SourceType.HtmlFile && urlStr.contains(android.net.Uri.encode(file.name))) {
                                    try {
                                        val stream = java.io.FileInputStream(file)
                                        return WebResourceResponse("text/html", "UTF-8", stream)
                                    } catch (e: Exception) {
                                        e.printStackTrace()
                                    }
                                }
                                
                                return assetLoader?.shouldInterceptRequest(request.url) 
                                    ?: super.shouldInterceptRequest(view, request)
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView,
                                request: WebResourceRequest
                            ): Boolean {
                                val url = request.url.toString()
                                if (url.startsWith("http://") || url.startsWith("https://")) {
                                    try {
                                        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                                        ctx.startActivity(intent)
                                        return true
                                    } catch (e: Exception) {
                                        // Fallback if no browser is installed
                                    }
                                }
                                return super.shouldOverrideUrlLoading(view, request)
                            }

                            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                                super.onPageStarted(view, url, favicon)
                                pageFinished = false
                                removeCallbacks(restoreRunnable)
                            }

                            override fun onPageFinished(view: WebView, url: String?) {
                                super.onPageFinished(view, url)
                                pageFinished = true
                                scheduleRestoreIfNeeded()
                            }
                        }

                        // Setup scroll listener
                        setOnScrollChangeListener { _, _, scrollY, _, _ ->
                            handleScrollUpdate(scrollY)
                        }

                        // Load URL
                        if (currentPage.sourceType == SourceType.HtmlFile) {
                            val encodedName = android.net.Uri.encode(file.name)
                            loadUrl("https://appassets.androidplatform.net/local/$encodedName")
                        } else {
                            val htmlFiles = file.listFiles()?.filter { 
                                it.isFile && (it.name.endsWith(".html", ignoreCase = true) || it.name.endsWith(".htm", ignoreCase = true)) 
                            } ?: emptyList()
                            
                            val mainFile = htmlFiles.find { it.name.equals("index.html", ignoreCase = true) || it.name.equals("index.htm", ignoreCase = true) } 
                                ?: htmlFiles.firstOrNull()

                            if (mainFile != null) {
                                val path = mainFile.name
                                loadUrl("https://appassets.androidplatform.net/assets/$path")
                            } else {
                                loadData("<html><body><h1>HTML файл не найден в папке</h1></body></html>", "text/html", "UTF-8")
                            }
                        }
                        
                        webViewRef = webView
                    }
                },
                onRelease = { wv ->
                    restoreRunnableRef?.let { wv.removeCallbacks(it) }
                    if (webViewRef === wv) {
                        restoreRunnableRef = null
                        webViewRef = null
                    }
                    wv.onUserScrollAction = null
                    wv.setOnScrollChangeListener(null)
                    wv.setOnTouchListener(null)
                    wv.setOnGenericMotionListener(null)
                    wv.setOnKeyListener(null)
                    wv.stopLoading()
                    wv.destroy()
                }
            )
        }
    }
}

private fun isVerticalScrollKey(keyCode: Int): Boolean {
    return keyCode == KeyEvent.KEYCODE_DPAD_UP ||
        keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
        keyCode == KeyEvent.KEYCODE_PAGE_UP ||
        keyCode == KeyEvent.KEYCODE_PAGE_DOWN ||
        keyCode == KeyEvent.KEYCODE_SPACE ||
        keyCode == KeyEvent.KEYCODE_MOVE_HOME ||
        keyCode == KeyEvent.KEYCODE_MOVE_END
}

private const val RESTORE_RETRY_DELAY_MS = 150L
private const val SAVE_DEBOUNCE_MS = 600L

private class CustomWebView(context: android.content.Context) : WebView(context) {
    var onUserScrollAction: ((scrollChangedNow: Boolean) -> Unit)? = null

    fun getMaxScrollRange(): Int {
        if (height <= 0) return 0
        val extent = computeVerticalScrollExtent()
        if (extent <= 0) return 0
        return (computeVerticalScrollRange() - extent).coerceAtLeast(0)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val isVerticalScroll = action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ||
            action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD ||
            action == android.R.id.accessibilityActionPageDown ||
            action == android.R.id.accessibilityActionPageUp ||
            action == android.R.id.accessibilityActionScrollUp ||
            action == android.R.id.accessibilityActionScrollDown
        if (!isVerticalScroll) {
            return super.performAccessibilityAction(action, arguments)
        }
        val prevScrollY = scrollY
        val handled = super.performAccessibilityAction(action, arguments)
        val scrollChanged = scrollY != prevScrollY
        if (handled || scrollChanged) {
            onUserScrollAction?.invoke(scrollChanged)
        }
        return handled
    }
}
