package com.hstech.hsbrowser

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebRequestError
import java.io.File
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

class BrowserActivity : AppCompatActivity() {
    private lateinit var profile: Profile
    private lateinit var geckoView: GeckoView
    private var session: GeckoSession? = null

    private lateinit var urlBox: EditText
    private lateinit var progress: ProgressBar
    private lateinit var titleText: TextView
    private lateinit var subtitleText: TextView
    private lateinit var statusPill: TextView
    private lateinit var backNavBtn: FrameLayout
    private lateinit var forwardNavBtn: FrameLayout
    private lateinit var loadingOverlay: FrameLayout
    private lateinit var loadingStatus: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val myLaunchId: Long = System.nanoTime()

    private var cookiePayload: JSONArray = JSONArray()
    private var startLoaded = false
    private var sessionPushSent = false
    private var fpRegistered = false
    private var canGoBack = false
    private var canGoForward = false

    private var pendingAndroidPermCallback: GeckoSession.PermissionDelegate.Callback? = null
    private val androidPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val cb = pendingAndroidPermCallback
            pendingAndroidPermCallback = null
            if (cb != null) {
                val allGranted = results.isNotEmpty() && results.values.all { it }
                if (allGranted) cb.grant() else cb.reject()
            }
        }

    private val fallbackRunnable = Runnable {
        log("COOKIES", "Fallback timer fired startLoaded=$startLoaded")
        if (!startLoaded && !isFinishing && !isDestroyed) {
            showLoading("Opening profile...")
            loadStartOnce()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = false
        }

        synchronized(BrowserActivity::class.java) {
            pendingKillRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingKillRunnable = null
            activeActivityCount++
            currentLaunchId = myLaunchId
        }

        val raw = intent.getStringExtra("profile")?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        profile = ProfileParser.fromRaw(raw)
        log("BROWSER", "BrowserActivity onCreate profileId=${profile.id} name=${profile.name} launchId=$myLaunchId")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (canGoBack && session != null) {
                    session?.goBack()
                } else {
                    finish()
                }
            }
        })

        buildUi()
        beginLaunchPipeline()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.bgCanvas)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.cardBg)
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }

        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        backNavBtn = UiKit.iconCircleButton(this, UiKit.IconKind.BACK, UiKit.ink, UiKit.cardAlt, UiKit.border, 36, 16) {
            if (canGoBack) session?.goBack()
        }
        forwardNavBtn = UiKit.iconCircleButton(this, UiKit.IconKind.FORWARD, UiKit.ink, UiKit.cardAlt, UiKit.border, 36, 16) {
            if (canGoForward) session?.goForward()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(6)
        }
        updateHistoryButtons()

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleText = UiKit.text(this, profile.name, 14.5f, UiKit.ink, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        subtitleText = UiKit.text(this, "Preparing session...", 11f, UiKit.muted).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(titleText)
        titleCol.addView(subtitleText)

        val logsBtn = UiKit.iconCircleButton(this, UiKit.IconKind.BELL, UiKit.ink, UiKit.cardAlt, UiKit.border, 36, 16) {
            showLogsDialog()
        }
        val reloadBtn = UiKit.iconCircleButton(this, UiKit.IconKind.RELOAD, UiKit.emerald, UiKit.emeraldTint, UiKit.emeraldBorder, 36, 16) {
            session?.reload()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(6)
        }
        val closeBtn = UiKit.iconCircleButton(this, UiKit.IconKind.CLOSE, UiKit.rose, UiKit.roseTint, Color.TRANSPARENT, 36, 16) {
            finish()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(6)
        }

        navRow.addView(backNavBtn)
        navRow.addView(forwardNavBtn)
        navRow.addView(titleCol)
        navRow.addView(logsBtn)
        navRow.addView(reloadBtn)
        navRow.addView(closeBtn)
        topBar.addView(navRow)

        val urlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        urlBox = EditText(this).apply {
            setText(profile.startUrl)
            textSize = 13f
            setTextColor(UiKit.ink)
            setHintTextColor(UiKit.subtleText)
            hint = "Enter URL or search"
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_GO
            background = UiKit.rounded(this@BrowserActivity, UiKit.cardAlt, UiKit.border, 13, 1)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO) {
                    loadUrl(text.toString())
                    true
                } else false
            }
        }
        statusPill = UiKit.badge(this, profile.routeLabel, UiKit.emerald, UiKit.emeraldTint, 11).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
                leftMargin = dp(8)
            }
            setOnClickListener { showSessionSummaryDialog() }
        }
        urlRow.addView(urlBox)
        urlRow.addView(statusPill)
        topBar.addView(urlRow)

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(UiKit.emerald2)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply {
                topMargin = dp(8)
            }
        }
        topBar.addView(progress)
        root.addView(topBar)
        root.addView(UiKit.dividerView(this))

        val browserWrap = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            setBackgroundColor(Color.WHITE)
        }
        geckoView = GeckoView(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        browserWrap.addView(geckoView)

        loadingOverlay = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(Color.argb(232, 245, 247, 250))
        }
        val loadingCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiKit.rounded(this@BrowserActivity, UiKit.cardBg, UiKit.border, 22, 1)
            setPadding(dp(24), dp(24), dp(24), dp(22))
            elevation = dp(6).toFloat()
            layoutParams = FrameLayout.LayoutParams(dp(280), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        loadingCard.addView(UiKit.spinner(this, 44))
        loadingStatus = UiKit.text(this, "Preparing profile...", 15f, UiKit.ink, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        }
        loadingCard.addView(loadingStatus)
        loadingCard.addView(UiKit.badge(this, profile.name, UiKit.emerald, UiKit.emeraldTint, 12).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        })
        loadingCard.addView(UiKit.softButton(this, "View launch logs").apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply { topMargin = dp(16) }
            setOnClickListener { showLogsDialog() }
        })
        loadingOverlay.addView(loadingCard)
        browserWrap.addView(loadingOverlay)
        root.addView(browserWrap)

        setContentView(root)
        UiKit.applySystemInsets(topBar, browserWrap)
        UiKit.animateIn(loadingCard, 40)
    }

    private fun beginLaunchPipeline() {
        val hasAuto = profile.timezoneMode == "auto" || profile.languagesMode == "auto" || profile.geolocationMode == "auto"
        showLoading(if (hasAuto) "Resolving current IP region..." else "Loading cloud cookies...")

        executor.execute {
            val resolved = AutoGeoResolver.resolveForLaunch(this, profile)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    profile = resolved
                    statusPill.text = resolved.routeLabel
                    subtitleText.text = "${resolved.tzLabel} • ${resolved.language}"
                    if (hasAuto) showLoading("Loading cloud cookies...")
                }
            }
            val cookies = runCatching { ApiClient(this).cookiesForProfile(resolved) }
                .onFailure {
                    log("COOKIES", "cookiesForProfile failed: ${it.javaClass.simpleName}: ${it.message}; using metadata fallback")
                }
                .getOrElse { resolved.rawObject().optJSONArray("cookies") ?: JSONArray() }
            cookiePayload = cookies
            log("COOKIES", "Cookie payload ready count=${cookies.length()}")
            logCookieSummary(cookies)

            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    startGeckoSession(resolved, cookies)
                }
            }
        }
    }

    private fun startGeckoSession(resolved: Profile, cookies: JSONArray) {
        if (resolved.usesUnsupportedSocksAuth) {
            log("PROXY", "WARNING: Authenticated ${resolved.proxyType.uppercase()} proxy is not supported by GeckoView prefs without a local forwarder")
        }

        val runtime = createOrGetRuntime(resolved)
        val statePrefs = getSharedPreferences("hs_browser_state", Context.MODE_PRIVATE)
        val lastProfileId = statePrefs.getString("last_profile_id", null)
        val migrated = statePrefs.getBoolean("default_ctx_v1", false)
        val clearFlags: Long = when {
            !migrated || lastProfileId != resolved.id -> StorageController.ClearFlags.ALL
            cookies.length() > 0 -> StorageController.ClearFlags.COOKIES
            else -> 0L
        }

        if (clearFlags == 0L) {
            statePrefs.edit()
                .putString("last_profile_id", resolved.id)
                .putBoolean("default_ctx_v1", true)
                .apply()
            openSessionAndInstallBridge(runtime, resolved, cookies)
            return
        }

        showLoading(if (clearFlags == StorageController.ClearFlags.ALL) "Preparing clean session..." else "Refreshing cookie store...")
        var proceeded = false
        var guardRunnable: Runnable? = null
        fun proceedOnce(status: String) {
            if (proceeded || isFinishing || isDestroyed) return
            proceeded = true
            guardRunnable?.let { mainHandler.removeCallbacks(it) }
            guardRunnable = null
            statePrefs.edit()
                .putString("last_profile_id", resolved.id)
                .putBoolean("default_ctx_v1", true)
                .apply()
            log("STORAGE", status)
            openSessionAndInstallBridge(runtime, resolved, cookies)
        }

        val guard = Runnable { proceedOnce("Storage clear timed out; continuing launch") }
        guardRunnable = guard
        mainHandler.postDelayed(guard, 4000)

        runtime.storageController.clearData(clearFlags).accept(
            { runOnUiThread { proceedOnce("Cleared storage flags=$clearFlags prevProfile=${lastProfileId ?: "none"}") } },
            { err -> runOnUiThread { proceedOnce("Storage clear error=${err?.javaClass?.simpleName}: ${err?.message}; continuing") } },
        )
    }

    private fun openSessionAndInstallBridge(runtime: GeckoRuntime, resolved: Profile, cookies: JSONArray) {
        // Use standard firefox-default cookie context for reliable WebExtension cookies.set delivery;
        // cross-profile isolation is enforced above via StorageController.clearData on profile switches.
        val settings = GeckoSessionSettings.Builder()
            .userAgentOverride(resolved.userAgent)
            .useTrackingProtection(false)
            .viewportMode(
                if (resolved.userAgent.contains("Mobile", ignoreCase = true)) {
                    GeckoSessionSettings.VIEWPORT_MODE_MOBILE
                } else {
                    GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                },
            )
            .build()

        val geckoSession = GeckoSession(settings)
        session = geckoSession
        attachDelegates(geckoSession, resolved)

        geckoView.setSession(geckoSession)
        geckoSession.open(runtime)
        geckoSession.loadUri("about:blank")

        val statusMsg = if (cookies.length() > 0) "Applying ${cookies.length()} cookies..." else "Applying fingerprint..."
        showLoading(statusMsg)

        log("COOKIES", "Scheduling 30000ms fallback timer")
        mainHandler.postDelayed(fallbackRunnable, 30000)

        installBridgeExtension(runtime)
    }

    private fun attachDelegates(geckoSession: GeckoSession, resolved: Profile) {
        geckoSession.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean,
            ) {
                log("NAV", "Location changed url=${AppLog.redactUrl(url)} userGesture=$hasUserGesture")
                if (!url.isNullOrBlank() && !url.startsWith("javascript:") && url != "about:blank") {
                    urlBox.setText(url)
                }
            }

            override fun onCanGoBack(session: GeckoSession, canGoBackValue: Boolean) {
                canGoBack = canGoBackValue
                updateHistoryButtons()
            }

            override fun onCanGoForward(session: GeckoSession, canGoForwardValue: Boolean) {
                canGoForward = canGoForwardValue
                updateHistoryButtons()
            }

            override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                log("NAV", "New session requested uri=${AppLog.redactUrl(uri)}; loading in active tab")
                if (uri.isNotBlank()) session.loadUri(uri)
                return null
            }

            override fun onLoadError(session: GeckoSession, uri: String?, error: WebRequestError): GeckoResult<String>? {
                log("NAV", "Load error uri=${AppLog.redactUrl(uri)} category=${error.category} code=${error.code}")
                return null
            }
        }

        geckoSession.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(session: GeckoSession, title: String?) {
                if (!title.isNullOrBlank() && title != "about:blank") {
                    subtitleText.text = title
                }
            }

            override fun onCrash(session: GeckoSession) {
                log("BROWSER", "Gecko content process crashed")
                hideLoading()
            }

            override fun onKill(session: GeckoSession) {
                log("BROWSER", "Gecko content process killed")
                hideLoading()
            }
        }

        geckoSession.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                log("NAV", "Page start url=${AppLog.redactUrl(url)}")
                progress.progress = 12
                if (!fpRegistered && startLoaded) injectFallbackFingerprint(session)
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                log("NAV", "Page stop success=$success startLoaded=$startLoaded")
                progress.progress = 100
                if (startLoaded) hideLoading()
                if (!fpRegistered && startLoaded) injectFallbackFingerprint(session)
            }

            override fun onProgressChange(session: GeckoSession, progressValue: Int) {
                progress.progress = progressValue
            }
        }

        geckoSession.permissionDelegate = object : GeckoSession.PermissionDelegate {
            override fun onContentPermissionRequest(
                session: GeckoSession,
                perm: GeckoSession.PermissionDelegate.ContentPermission,
            ): GeckoResult<Int> {
                val value = when (perm.permission) {
                    GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION -> {
                        if (resolved.geoEnabled && resolved.geoMode != "block") {
                            GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                        } else {
                            GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
                        }
                    }
                    GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION ->
                        GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
                    else -> GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                }
                log("PERM", "Content permission=${perm.permission} uri=${AppLog.redactUrl(perm.uri)} decision=$value")
                return GeckoResult.fromValue(value)
            }

            override fun onMediaPermissionRequest(
                session: GeckoSession,
                uri: String,
                video: Array<GeckoSession.PermissionDelegate.MediaSource>?,
                audio: Array<GeckoSession.PermissionDelegate.MediaSource>?,
                callback: GeckoSession.PermissionDelegate.MediaCallback,
            ) {
                log("PERM", "Media permission uri=${AppLog.redactUrl(uri)} webrtc=${resolved.effectiveWebRtc}")
                if (resolved.effectiveWebRtc == "disable") {
                    callback.reject()
                } else {
                    callback.grant(video?.firstOrNull(), audio?.firstOrNull())
                }
            }

            override fun onAndroidPermissionsRequest(
                session: GeckoSession,
                permissions: Array<out String>?,
                callback: GeckoSession.PermissionDelegate.Callback,
            ) {
                val list = permissions?.filter { it.isNotBlank() }.orEmpty()
                if (list.isEmpty()) {
                    callback.reject()
                    return
                }
                val blockedLocation = !resolved.geoEnabled && list.any {
                    it == Manifest.permission.ACCESS_FINE_LOCATION || it == Manifest.permission.ACCESS_COARSE_LOCATION
                }
                val blockedMedia = resolved.effectiveWebRtc == "disable" && list.any {
                    it == Manifest.permission.CAMERA || it == Manifest.permission.RECORD_AUDIO
                }
                if (blockedLocation || blockedMedia) {
                    callback.reject()
                    return
                }
                pendingAndroidPermCallback?.reject()
                pendingAndroidPermCallback = callback
                androidPermLauncher.launch(list.toTypedArray())
            }
        }

        geckoSession.promptDelegate = object : GeckoSession.PromptDelegate {
            override fun onAuthPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.AuthPrompt,
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val flags = prompt.authOptions.flags
                val isProxyAuth = flags and GeckoSession.PromptDelegate.AuthPrompt.AuthOptions.Flags.PROXY != 0
                val previousFailed = flags and GeckoSession.PromptDelegate.AuthPrompt.AuthOptions.Flags.PREVIOUS_FAILED != 0
                log("AUTH", "Auth prompt proxy=$isProxyAuth previousFailed=$previousFailed proxyEnabled=${resolved.proxyEnabled} auth=${resolved.hasProxyAuth}")
                return if (isProxyAuth && !previousFailed && resolved.isProxied && resolved.proxyUser.isNotBlank()) {
                    GeckoResult.fromValue(prompt.confirm(resolved.proxyUser, resolved.proxyPass))
                } else {
                    GeckoResult.fromValue(prompt.dismiss())
                }
            }

            override fun onAlertPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.AlertPrompt,
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                var done = false
                AlertDialog.Builder(this@BrowserActivity)
                    .setTitle(prompt.title ?: profile.name)
                    .setMessage(prompt.message ?: "")
                    .setPositiveButton("OK") { _, _ ->
                        if (!done) {
                            done = true
                            result.complete(prompt.dismiss())
                        }
                    }
                    .setOnCancelListener {
                        if (!done) {
                            done = true
                            result.complete(prompt.dismiss())
                        }
                    }
                    .show()
                return result
            }

            override fun onButtonPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.ButtonPrompt,
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                var done = false
                AlertDialog.Builder(this@BrowserActivity)
                    .setTitle(prompt.title ?: profile.name)
                    .setMessage(prompt.message ?: "")
                    .setPositiveButton("OK") { _, _ ->
                        if (!done) {
                            done = true
                            result.complete(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.POSITIVE))
                        }
                    }
                    .setNegativeButton("Cancel") { _, _ ->
                        if (!done) {
                            done = true
                            result.complete(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.NEGATIVE))
                        }
                    }
                    .setOnCancelListener {
                        if (!done) {
                            done = true
                            result.complete(prompt.dismiss())
                        }
                    }
                    .show()
                return result
            }

            override fun onTextPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.TextPrompt,
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                var done = false
                val input = EditText(this@BrowserActivity).apply { setText(prompt.defaultValue ?: "") }
                AlertDialog.Builder(this@BrowserActivity)
                    .setTitle(prompt.title ?: profile.name)
                    .setMessage(prompt.message ?: "")
                    .setView(input)
                    .setPositiveButton("OK") { _, _ ->
                        if (!done) {
                            done = true
                            result.complete(prompt.confirm(input.text.toString()))
                        }
                    }
                    .setNegativeButton("Cancel") { _, _ ->
                        if (!done) {
                            done = true
                            result.complete(prompt.dismiss())
                        }
                    }
                    .setOnCancelListener {
                        if (!done) {
                            done = true
                            result.complete(prompt.dismiss())
                        }
                    }
                    .show()
                return result
            }
        }
    }

    private fun installBridgeExtension(runtime: GeckoRuntime) {
        val prefs = getSharedPreferences("hs_ext_state", Context.MODE_PRIVATE)
        val targetVersion = "1.7"
        val installedVer = prefs.getString("ext_ver", null)
        val uri = "resource://android/assets/extensions/hscookies/"
        val useInstall = installedVer != targetVersion
        log("EXT", if (useInstall) "installBuiltIn called for hscookies v$targetVersion" else "ensureBuiltIn called for hscookies v$targetVersion")

        val op = if (useInstall) {
            runtime.webExtensionController.installBuiltIn(uri)
        } else {
            runtime.webExtensionController.ensureBuiltIn(uri, "hscookies@hsbrowser")
        }
        op.accept(
            { extension: WebExtension? ->
                log("EXT", "Bridge ready extensionPresent=${extension != null} storedPortPresent=${cookiePort != null}")
                if (extension != null) {
                    prefs.edit().putString("ext_ver", targetVersion).apply()
                    extension.setMessageDelegate(cookieMessageDelegate, "hscookies")
                    session?.webExtensionController?.setMessageDelegate(extension, cookieMessageDelegate, "hscookies")
                    pushSessionViaPort()
                } else {
                    log("EXT", "Extension null; opening startUrl")
                    loadStartOnce()
                }
            },
            { error: Throwable? ->
                log("EXT", "Bridge install/ensure failed: ${error?.javaClass?.simpleName}: ${error?.message}; opening startUrl")
                loadStartOnce()
            },
        )
    }

    private fun buildFingerprintPayload(): JSONObject {
        val lat = profile.geoLat.toDoubleOrNull()
        val lng = profile.geoLng.toDoubleOrNull()
        val langs = JSONArray().apply {
            profile.languages.forEach { put(it) }
        }
        return JSONObject()
            .put("userAgent", profile.userAgent)
            .put("platform", profile.platform)
            .put("vendor", profile.vendor)
            .put("language", profile.language)
            .put("languages", langs)
            .put("timezone", profile.timezone)
            .put("geoEnabled", profile.geoEnabled && profile.geoMode != "block")
            .put("geoLat", lat ?: JSONObject.NULL)
            .put("geoLng", lng ?: JSONObject.NULL)
            .put("geoAccuracy", profile.geoAccuracy)
            .put("webrtcMode", profile.effectiveWebRtc)
            .put("canvasNoise", profile.canvasNoise)
            .put("audioNoise", profile.audioNoise)
            .put("cpuCores", profile.cpuCores)
            .put("deviceMemory", profile.deviceMemory)
            .put("screenWidth", profile.screenWidth)
            .put("screenHeight", profile.screenHeight)
            .put("pixelRatio", profile.pixelRatio)
            .put("doNotTrack", profile.doNotTrack)
            .put("seed", profile.seed)
    }

    private fun buildSessionPayload(): JSONObject =
        JSONObject()
            .put("type", "prepareSession")
            .put("contextId", "")
            .put("startUrl", profile.startUrl)
            .put("cookiesJson", cookiePayload.toString())
            .put("fingerprint", buildFingerprintPayload())

    private fun pushSessionViaPort(): Boolean {
        if (currentLaunchId != myLaunchId) return false
        if (sessionPushSent) {
            log("EXT", "Session push skipped: already sent for this launch")
            return false
        }
        val port = cookiePort ?: run {
            log("EXT", "Session push waiting: no native port yet")
            return false
        }
        return runCatching {
            port.setDelegate(cookiePortDelegate)
            port.postMessage(buildSessionPayload())
            sessionPushSent = true
            log("EXT", "prepareSession sent via port cookies=${cookiePayload.length()} contextId=${profile.id}")
            true
        }.onFailure {
            log("EXT", "prepareSession send failed: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrElse { false }
    }

    private val cookiePortDelegate = object : WebExtension.PortDelegate {
        override fun onPortMessage(message: Any, port: WebExtension.Port) {
            if (currentLaunchId != myLaunchId) return
            val msg = message as? JSONObject ?: return
            when (msg.optString("type")) {
                "log" -> log("EXT", msg.optString("message"))
                "sessionReady", "cookiesDone" -> {
                    val count = msg.optInt("count", 0)
                    val verified = msg.optInt("verifiedCount", count)
                    val total = msg.optInt("total", cookiePayload.length())
                    fpRegistered = msg.optBoolean("fpRegistered", false)
                    log(
                        "EXT",
                        "${msg.optString("type")} received count=$count/$total verified=$verified fpRegistered=$fpRegistered storeId=${msg.optString("storeId")} error=${msg.optString("error")}",
                    )
                    handleSessionReady(count, total)
                }
                "ready" -> {
                    log("EXT", "Port ready received; pushing session config")
                    pushSessionViaPort()
                }
                else -> log("EXT", "Port message type=${msg.optString("type")}")
            }
        }

        override fun onDisconnect(port: WebExtension.Port) {
            log("EXT", "Native port disconnected; clearing stored port")
            if (cookiePort === port) cookiePort = null
            if (currentLaunchId == myLaunchId) sessionPushSent = false
        }
    }

    private val cookieMessageDelegate = object : WebExtension.MessageDelegate {
        override fun onConnect(port: WebExtension.Port) {
            if (currentLaunchId != myLaunchId) return
            log("EXT", "Native port connected name=${port.name}")
            cookiePort = port
            port.setDelegate(cookiePortDelegate)
            pushSessionViaPort()
        }

        override fun onMessage(
            nativeApp: String,
            message: Any,
            sender: WebExtension.MessageSender,
        ): GeckoResult<Any> {
            val msg = message as? JSONObject
            val type = msg?.optString("type") ?: ""
            return when (type) {
                "log" -> {
                    log("EXT", msg?.optString("message") ?: "")
                    GeckoResult.fromValue<Any>(JSONObject().put("ok", true))
                }
                "getSession" -> {
                    if (currentLaunchId != myLaunchId) {
                        return GeckoResult.fromValue<Any>(JSONObject().put("ok", false))
                    }
                    sessionPushSent = true
                    log("EXT", "getSession fallback requested; returning cookies=${cookiePayload.length()} contextId=${profile.id}")
                    GeckoResult.fromValue<Any>(buildSessionPayload())
                }
                "sessionReady", "cookiesDone" -> {
                    val count = msg?.optInt("count", 0) ?: 0
                    val verified = msg?.optInt("verifiedCount", count) ?: count
                    val total = msg?.optInt("total", cookiePayload.length()) ?: cookiePayload.length()
                    fpRegistered = msg?.optBoolean("fpRegistered", false) ?: false
                    log(
                        "EXT",
                        "$type (msg) count=$count/$total verified=$verified fpRegistered=$fpRegistered storeId=${msg?.optString("storeId")} error=${msg?.optString("error")}",
                    )
                    handleSessionReady(count, total)
                    GeckoResult.fromValue<Any>(JSONObject().put("ok", true))
                }
                else -> {
                    log("EXT", "Unknown native message type=$type")
                    GeckoResult.fromValue<Any>(JSONObject().put("ok", false))
                }
            }
        }
    }

    private var readyOpenRunnable: Runnable? = null

    private fun handleSessionReady(count: Int, total: Int) {
        mainHandler.removeCallbacks(fallbackRunnable)
        readyOpenRunnable?.let { mainHandler.removeCallbacks(it) }
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (total > 0) {
                showLoading("Cookies applied: $count/$total")
                val runnable = Runnable {
                    if (!isFinishing && !isDestroyed) {
                        if (startLoaded) session?.reload() else loadStartOnce()
                    }
                }
                readyOpenRunnable = runnable
                mainHandler.postDelayed(runnable, 1800)
            } else {
                showLoading("Profile ready")
                if (!startLoaded) loadStartOnce()
            }
        }
    }

    private fun loadStartOnce() {
        mainHandler.removeCallbacks(fallbackRunnable)
        if (startLoaded) return
        startLoaded = true
        log("NAV", "Opening startUrl=${AppLog.redactUrl(profile.startUrl)}")
        loadUrl(profile.startUrl)
    }

    private fun loadUrl(input: String) {
        val clean = input.trim()
        if (clean.isBlank()) return
        val url = when {
            clean.startsWith("http://") || clean.startsWith("https://") || clean.startsWith("about:") -> clean
            clean.contains(".") && !clean.contains(" ") -> "https://$clean"
            else -> "https://www.google.com/search?q=" + URLEncoder.encode(clean, StandardCharsets.UTF_8.name())
        }
        urlBox.setText(url)
        session?.loadUri(url)
    }

    private fun injectFallbackFingerprint(geckoSession: GeckoSession) {
        val cfg = buildFingerprintPayload()
        val js = """
            (function(cfg){
              try {
                if (window.__hsFpDone) return;
                window.__hsFpDone = true;
                Object.defineProperty(navigator, 'language', { get: function(){ return cfg.language; }, configurable: true });
                Object.defineProperty(navigator, 'languages', { get: function(){ return cfg.languages; }, configurable: true });
                if (cfg.cpuCores > 0) Object.defineProperty(navigator, 'hardwareConcurrency', { get: function(){ return cfg.cpuCores; }, configurable: true });
              } catch(e) {}
            })($cfg);
        """.trimIndent()
        runCatching {
            geckoSession.loadUri("javascript:" + URLEncoder.encode(js, StandardCharsets.UTF_8.name()).replace("+", "%20"))
        }
    }

    private fun createOrGetRuntime(resolved: Profile): GeckoRuntime {
        synchronized(BrowserActivity::class.java) {
            val sig = "${resolved.proxyEnabled}|${resolved.proxyType}|${resolved.proxyHost}|${resolved.proxyPort}|${resolved.language}|${resolved.effectiveWebRtc}|${resolved.geoEnabled}|${resolved.allowDevTools}"
            runtimeInstance?.let { existing ->
                log("RUNTIME", "Reusing existing GeckoRuntime sameConfig=${sig == activeConfigSignature}")
                return existing
            }
            val config = writeGeckoConfig(resolved)
            val contentBlocking = ContentBlocking.Settings.Builder()
                .cookieBehavior(ContentBlocking.CookieBehavior.ACCEPT_ALL)
                .build()
            val settings = GeckoRuntimeSettings.Builder()
                .configFilePath(config.absolutePath)
                .contentBlocking(contentBlocking)
                .locales(arrayOf(resolved.language))
                .remoteDebuggingEnabled(resolved.allowDevTools)
                .build()
            log("RUNTIME", "Creating GeckoRuntime locale=${resolved.language} remoteDebugging=${resolved.allowDevTools}")
            val created = GeckoRuntime.create(this, settings)
            runtimeInstance = created
            activeConfigSignature = sig
            return created
        }
    }

    private fun writeGeckoConfig(resolved: Profile): File {
        val file = File(filesDir, "geckoview-config.yaml")
        val prefs = mutableListOf<String>()
        prefs += "  intl.accept_languages: \"${yamlEscape(resolved.language)}\""
        prefs += "  geo.enabled: ${resolved.geoEnabled && resolved.geoMode != "block"}"
        prefs += "  privacy.purge_trackers.enabled: false"

        when (resolved.effectiveWebRtc) {
            "disable" -> prefs += "  media.peerconnection.enabled: false"
            "real" -> {
                prefs += "  media.peerconnection.enabled: true"
                prefs += "  media.peerconnection.ice.no_host: false"
                prefs += "  media.peerconnection.ice.default_address_only: false"
            }
            else -> {
                prefs += "  media.peerconnection.enabled: true"
                prefs += "  media.peerconnection.ice.no_host: true"
                prefs += "  media.peerconnection.ice.default_address_only: true"
            }
        }

        if (resolved.isProxied) {
            val port = resolved.proxyPort.toIntOrNull() ?: 0
            val host = yamlEscape(resolved.proxyHost)
            prefs += "  network.proxy.type: 1"
            when (resolved.proxyType.lowercase()) {
                "socks4", "socks5" -> {
                    prefs += "  network.proxy.socks: \"$host\""
                    prefs += "  network.proxy.socks_port: $port"
                    prefs += "  network.proxy.socks_version: ${if (resolved.proxyType.lowercase() == "socks4") 4 else 5}"
                    prefs += "  network.proxy.socks_remote_dns: true"
                }
                else -> {
                    prefs += "  network.proxy.http: \"$host\""
                    prefs += "  network.proxy.http_port: $port"
                    prefs += "  network.proxy.ssl: \"$host\""
                    prefs += "  network.proxy.ssl_port: $port"
                }
            }
            prefs += "  network.proxy.no_proxies_on: \"localhost,127.0.0.1\""
        } else {
            prefs += "  network.proxy.type: 0"
        }

        val yaml = buildString {
            appendLine("prefs:")
            prefs.forEach { appendLine(it) }
        }
        file.writeText(yaml)
        log("RUNTIME", "Gecko prefs written count=${prefs.size}")
        return file
    }

    private fun yamlEscape(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "").replace("\n", "")

    private fun logCookieSummary(cookies: JSONArray) {
        var expired = 0
        var httpOnly = 0
        var secure = 0
        val domains = linkedMapOf<String, Int>()
        val names = mutableListOf<String>()
        val nowSeconds = System.currentTimeMillis() / 1000
        for (i in 0 until cookies.length()) {
            val cookie = cookies.optJSONObject(i) ?: continue
            val domain = cookie.optString("domain").ifBlank {
                runCatching { java.net.URI(cookie.optString("url")).host ?: "" }.getOrElse { "" }
            }
            if (domain.isNotBlank()) domains[domain] = (domains[domain] ?: 0) + 1
            if (cookie.optBoolean("httpOnly", false)) httpOnly++
            if (cookie.optBoolean("secure", false)) secure++
            val rawExp = cookie.optDouble("expires", cookie.optDouble("expirationDate", 0.0))
            val expires = if (rawExp > 1e11) rawExp / 1000.0 else rawExp
            val isExpired = expires > 0 && expires < nowSeconds
            if (isExpired) expired++
            val cname = cookie.optString("name")
            if (cname.isNotBlank() && names.size < 25) {
                names += if (isExpired) "$cname(exp)" else cname
            }
        }
        val topDomains = domains.entries.sortedByDescending { it.value }.take(8).joinToString(", ") { "${it.key}:${it.value}" }
        log("COOKIES", "Summary total=${cookies.length()} expired=$expired httpOnly=$httpOnly secure=$secure topDomains=[$topDomains] names=[${names.joinToString(", ")}]")
    }

    private fun updateHistoryButtons() {
        backNavBtn.alpha = if (canGoBack) 1f else 0.38f
        backNavBtn.isEnabled = canGoBack
        forwardNavBtn.alpha = if (canGoForward) 1f else 0.38f
        forwardNavBtn.isEnabled = canGoForward
    }

    private fun showLoading(text: String) {
        log("UI", "showLoading: $text")
        if (::loadingStatus.isInitialized) loadingStatus.text = text
        if (::loadingOverlay.isInitialized && loadingOverlay.visibility != View.VISIBLE) {
            loadingOverlay.alpha = 1f
            loadingOverlay.visibility = View.VISIBLE
        }
    }

    private fun hideLoading() {
        if (::loadingOverlay.isInitialized && loadingOverlay.visibility == View.VISIBLE) {
            UiKit.fadeOut(loadingOverlay)
        }
    }

    private fun showSessionSummaryDialog() {
        val summary = buildString {
            appendLine("Profile: ${profile.name}")
            appendLine("Route: ${profile.routeLabel}")
            appendLine("Language: ${profile.language} (${profile.languagesMode})")
            appendLine("Timezone: ${profile.tzLabel}")
            appendLine("Geolocation: ${profile.geoLabel}")
            appendLine("WebRTC: ${profile.rtcLabel}")
            appendLine("Canvas / Audio noise: ${profile.canvasNoise} / ${profile.audioNoise}")
            appendLine("Bridge FP script: $fpRegistered")
            if (profile.usesUnsupportedSocksAuth) {
                appendLine("\nWarning: Authenticated ${profile.proxyType.uppercase()} proxy is not supported on mobile yet.")
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Active Profile Settings")
            .setMessage(summary.trim())
            .setPositiveButton("OK", null)
            .show()
    }

    private fun showLogsDialog() {
        val logText = TextView(this).apply {
            text = AppLog.read(this@BrowserActivity)
            textSize = 11f
            setTextColor(UiKit.ink)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val scroll = ScrollView(this).apply { addView(logText) }
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        AlertDialog.Builder(this)
            .setTitle("Launch logs")
            .setView(scroll)
            .setPositiveButton("Copy") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("HS Browser logs", logText.text.toString()))
            }
            .setNeutralButton("Refresh") { _, _ -> showLogsDialog() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun log(area: String, message: String) {
        AppLog.log(this, area, message)
    }

    override fun onDestroy() {
        log("BROWSER", "onDestroy isFinishing=$isFinishing launchId=$myLaunchId")
        mainHandler.removeCallbacks(fallbackRunnable)
        readyOpenRunnable?.let { mainHandler.removeCallbacks(it) }
        readyOpenRunnable = null
        pendingAndroidPermCallback?.reject()
        pendingAndroidPermCallback = null
        session?.let { s ->
            runCatching { s.close() }
                .onSuccess { log("BROWSER", "GeckoSession closed") }
                .onFailure { log("BROWSER", "GeckoSession close failed: ${it.javaClass.simpleName}") }
        }
        session = null
        super.onDestroy()

        synchronized(BrowserActivity::class.java) {
            activeActivityCount = (activeActivityCount - 1).coerceAtLeast(0)
            if (isFinishing && activeActivityCount == 0) {
                val killer = Runnable {
                    synchronized(BrowserActivity::class.java) {
                        if (activeActivityCount == 0) {
                            log("BROWSER", "Terminating :browser process cleanly")
                            Process.killProcess(Process.myPid())
                        }
                    }
                }
                pendingKillRunnable = killer
                mainHandler.postDelayed(killer, 300)
            }
        }
    }

    private fun dp(value: Int): Int = UiKit.dp(this, value)

    companion object {
        @Volatile private var runtimeInstance: GeckoRuntime? = null
        @Volatile private var cookiePort: WebExtension.Port? = null
        @Volatile private var activeConfigSignature: String = ""
        @Volatile private var activeActivityCount: Int = 0
        @Volatile private var currentLaunchId: Long = 0L
        @Volatile private var pendingKillRunnable: Runnable? = null
    }
}
