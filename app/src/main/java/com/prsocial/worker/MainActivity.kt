package com.prsocial.worker

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Rational
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "pr_worker_prefs"
        private const val KEY_PROFILES = "api_profiles_json"
        private const val KEY_ACTIVE_PROFILE = "active_profile_idx"
        private const val KEY_IG_ACCOUNTS = "ig_accounts_json"
        private const val KEY_ACTIVE_IG = "active_ig_idx"
        private const val KEY_PENDING_REPORTS = "pending_reports_json"
        private const val BATCH_SIZE = 3
        private const val SERVICE_ID = 206
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: SharedPreferences

    private lateinit var formContainer: LinearLayout
    private lateinit var labelInput: EditText
    private lateinit var baseUrlInput: EditText
    private lateinit var apiTokenInput: EditText
    private lateinit var igUsernameInput: EditText
    private lateinit var apiProfileSpinner: Spinner
    private lateinit var igAccountSpinner: Spinner
    private lateinit var orderFetchSpinner: Spinner
    private lateinit var modeSpinner: Spinner
    private lateinit var logScroll: ScrollView
    private lateinit var logText: TextView
    private lateinit var webView: WebView

    private val profiles = mutableListOf<ApiProfile>()
    private val igAccounts = mutableListOf<String>()
    private val orderQueue = ArrayDeque<JSONObject>()
    private val seenOrderIds = LinkedHashSet<String>()

    private var workerScript: String = ""
    private var runnerJob: Job? = null
    private var isRunning = false
    private var isFormHidden = false
    private var floodUntilElapsedMs = 0L
    private var activeOrder: JSONObject? = null
    private var activeOrderFinished = false
    private var startElapsedMs = 0L

    data class ApiProfile(
        val label: String,
        val baseUrl: String,
        val apiToken: String
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("label", label)
            .put("baseUrl", baseUrl)
            .put("apiToken", apiToken)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        startElapsedMs = SystemClock.elapsedRealtime()
        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        workerScript = assets.open("ig_action_worker.js").bufferedReader().use { it.readText() }

        bindViews()
        setupSpinners()
        loadProfiles()
        loadIgAccounts()
        setupWebView()
        bindActions()
        flushPendingReportsAsync()
        appendLog("READY | SINGLE/BATCH + IG ADD/DEL enabled")
    }

    private fun bindViews() {
        formContainer = findViewById(R.id.formContainer)
        labelInput = findViewById(R.id.labelInput)
        baseUrlInput = findViewById(R.id.baseUrlInput)
        apiTokenInput = findViewById(R.id.apiTokenInput)
        igUsernameInput = findViewById(R.id.igUsernameInput)
        apiProfileSpinner = findViewById(R.id.apiProfileSpinner)
        igAccountSpinner = findViewById(R.id.igAccountSpinner)
        orderFetchSpinner = findViewById(R.id.orderFetchSpinner)
        modeSpinner = findViewById(R.id.modeSpinner)
        logScroll = findViewById(R.id.logScroll)
        logText = findViewById(R.id.logText)
        webView = findViewById(R.id.webView)
    }

    private fun darkSpinnerAdapter(items: List<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                v.setTextColor(Color.WHITE)
                return v
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getDropDownView(position, convertView, parent) as TextView
                v.setBackgroundColor(Color.parseColor("#1A2436"))
                v.setTextColor(Color.WHITE)
                return v
            }
        }.apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
    }

    private fun setupSpinners() {
        orderFetchSpinner.adapter = darkSpinnerAdapter(listOf("SINGLE", "BATCH"))
        orderFetchSpinner.setSelection(1) // Default BATCH
        modeSpinner.adapter = darkSpinnerAdapter(listOf("AUTO", "FOLLOW", "LIKE", "FOLLOW_AND_LIKE"))
    }

    private fun loadProfiles() {
        profiles.clear()
        val raw = prefs.getString(KEY_PROFILES, "[]") ?: "[]"
        val arr = JSONArray(raw)
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            profiles.add(
                ApiProfile(
                    label = obj.optString("label", "API ${i + 1}"),
                    baseUrl = obj.optString("baseUrl", "https://api.pr.social/api/v1"),
                    apiToken = obj.optString("apiToken", "")
                )
            )
        }
        refreshProfileSpinner()
        if (profiles.isNotEmpty()) {
            val idx = prefs.getInt(KEY_ACTIVE_PROFILE, 0).coerceIn(0, profiles.lastIndex)
            apiProfileSpinner.setSelection(idx)
            fillProfileFields(profiles[idx])
        }
    }

    private fun refreshProfileSpinner() {
        val labels = profiles.map { "${it.label} (${it.baseUrl.removePrefix("https://")})" }
        apiProfileSpinner.adapter = darkSpinnerAdapter(labels)
    }

    private fun fillProfileFields(p: ApiProfile) {
        labelInput.setText(p.label)
        baseUrlInput.setText(p.baseUrl)
        apiTokenInput.setText(p.apiToken)
    }

    private fun saveProfiles() {
        val arr = JSONArray()
        profiles.forEach { arr.put(it.toJson()) }
        prefs.edit()
            .putString(KEY_PROFILES, arr.toString())
            .putInt(KEY_ACTIVE_PROFILE, apiProfileSpinner.selectedItemPosition.coerceAtLeast(0))
            .apply()
    }

    private fun loadIgAccounts() {
        igAccounts.clear()
        val raw = prefs.getString(KEY_IG_ACCOUNTS, "[]") ?: "[]"
        val arr = JSONArray(raw)
        for (i in 0 until arr.length()) {
            val u = arr.optString(i, "").trim()
            if (u.isNotEmpty() && !igAccounts.contains(u)) igAccounts.add(u)
        }
        refreshIgSpinner()
        if (igAccounts.isNotEmpty()) {
            val idx = prefs.getInt(KEY_ACTIVE_IG, 0).coerceIn(0, igAccounts.lastIndex)
            igAccountSpinner.setSelection(idx)
        }
    }

    private fun refreshIgSpinner() {
        igAccountSpinner.adapter = darkSpinnerAdapter(igAccounts.toList())
    }

    private fun saveIgAccounts() {
        val arr = JSONArray()
        igAccounts.forEach { arr.put(it) }
        prefs.edit()
            .putString(KEY_IG_ACCOUNTS, arr.toString())
            .putInt(KEY_ACTIVE_IG, igAccountSpinner.selectedItemPosition.coerceAtLeast(0))
            .apply()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = "Mozilla/5.0 (Linux; Android 14; Redmi Note 10S) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        }
        webView.webChromeClient = WebChromeClient()
        webView.addJavascriptInterface(WorkerBridge(), "WorkerBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val order = activeOrder ?: return
                if (activeOrderFinished) return
                val orderId = order.optString("id")
                val action = order.optString("action", "follow")
                val mode = modeSpinner.selectedItem?.toString() ?: "AUTO"
                appendLog("WEB: Loaded $url")
                injectWorker(orderId, action, mode)
            }
        }
    }

    private fun injectWorker(orderId: String, action: String, mode: String) {
        val cfg = JSONObject()
            .put("orderId", orderId)
            .put("action", action)
            .put("mode", mode)
            .put("waitMs", 14000)

        val js = """
            $workerScript
            if (typeof window.__prStartOrder === 'function') {
              window.__prStartOrder(${cfg});
            }
        """.trimIndent()

        webView.evaluateJavascript(js, null)
        appendLog("JS: Injected worker for order [$orderId]")
    }

    private fun bindActions() {
        findViewById<Button>(R.id.saveVerifyBtn).setOnClickListener {
            val label = labelInput.text.toString().trim().ifEmpty { "API" }
            val baseUrl = baseUrlInput.text.toString().trim().trimEnd('/')
            val token = apiTokenInput.text.toString().trim()
            if (baseUrl.isEmpty() || token.isEmpty()) {
                Toast.makeText(this, "Base URL & Token lagbe", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val existingIdx = profiles.indexOfFirst { it.baseUrl == baseUrl && it.apiToken == token }
            val profile = ApiProfile(label, baseUrl, token)
            if (existingIdx >= 0) profiles[existingIdx] = profile else profiles.add(profile)
            refreshProfileSpinner()
            val idx = profiles.indexOf(profile).coerceAtLeast(0)
            apiProfileSpinner.setSelection(idx)
            saveProfiles()
            appendLog("SAVED API: $label")
        }

        findViewById<Button>(R.id.delApiBtn).setOnClickListener {
            val idx = apiProfileSpinner.selectedItemPosition
            if (idx in profiles.indices) {
                profiles.removeAt(idx)
                refreshProfileSpinner()
                saveProfiles()
                appendLog("DELETED API #$idx")
            }
        }

        findViewById<Button>(R.id.addIgBtn).setOnClickListener {
            val username = igUsernameInput.text.toString().trim().removePrefix("@")
            if (username.isEmpty()) {
                Toast.makeText(this, "IG username de", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!igAccounts.contains(username)) {
                igAccounts.add(username)
            }
            refreshIgSpinner()
            val idx = igAccounts.indexOf(username).coerceAtLeast(0)
            igAccountSpinner.setSelection(idx)
            igUsernameInput.setText("")
            saveIgAccounts()
            appendLog("ADDED IG: $username")
        }

        findViewById<Button>(R.id.delIgBtn).setOnClickListener {
            val idx = igAccountSpinner.selectedItemPosition
            if (idx in igAccounts.indices) {
                val removed = igAccounts.removeAt(idx)
                refreshIgSpinner()
                if (igAccounts.isNotEmpty()) {
                    igAccountSpinner.setSelection(idx.coerceAtMost(igAccounts.lastIndex))
                }
                saveIgAccounts()
                appendLog("DELETED IG: $removed")
            } else {
                Toast.makeText(this, "Delete korar moto IG nai", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.startBtn).setOnClickListener { startRunner() }
        findViewById<Button>(R.id.stopBtn).setOnClickListener { stopRunner() }

        findViewById<Button>(R.id.pipBtn).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(9, 16))
                    .build()
                enterPictureInPictureMode(params)
            }
        }

        findViewById<Button>(R.id.logsBtn).setOnClickListener {
            logScroll.visibility = if (logScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        findViewById<Button>(R.id.igLoginBtn).setOnClickListener {
            stopRunner()
            webView.loadUrl("https://www.instagram.com/accounts/login/")
            appendLog("IG LOGIN: Opened login page")
        }

        findViewById<Button>(R.id.hideFormBtn).setOnClickListener {
            isFormHidden = !isFormHidden
            formContainer.visibility = if (isFormHidden) View.GONE else View.VISIBLE
            (it as Button).text = if (isFormHidden) "SHOW FORM" else "HIDE FORM"
        }
    }

    private fun startRunner() {
        val profile = currentProfile() ?: run {
            Toast.makeText(this, "Age API profile save kor", Toast.LENGTH_SHORT).show()
            return
        }
        if (isRunning) return

        isRunning = true
        val fetchMode = orderFetchSpinner.selectedItem?.toString() ?: "BATCH"
        val mode = modeSpinner.selectedItem?.toString() ?: "AUTO"
        val ig = currentIgAccount() ?: "none"
        appendLog("STARTED | fetch=$fetchMode | mode=$mode | ig=$ig")

        runnerJob = scope.launch {
            while (isActive && isRunning) {
                flushPendingReportsAsync()

                val currentFetchMode = orderFetchSpinner.selectedItem?.toString() ?: "BATCH"
                val targetQueueSize = if (currentFetchMode == "BATCH") BATCH_SIZE else 1
                val now = SystemClock.elapsedRealtime()

                if (orderQueue.size < targetQueueSize && now >= floodUntilElapsedMs) {
                    val fetched = fetchOrders(profile, targetQueueSize - orderQueue.size)
                    for (item in fetched) {
                        val id = item.optString("id")
                        if (id.isNotEmpty() && seenOrderIds.add(id)) {
                            orderQueue.addLast(item)
                        }
                    }
                    if (orderQueue.isNotEmpty()) {
                        appendLog("$currentFetchMode: Queued ${orderQueue.size} orders")
                    }
                }

                val nextOrder = orderQueue.pollFirst()
                if (nextOrder == null) {
                    val waitMs = if (now < floodUntilElapsedMs) (floodUntilElapsedMs - now) else 4500L
                    delay(waitMs.coerceIn(1500L, 60000L))
                    continue
                }

                executeSingleOrder(nextOrder)
                delay(2500L)
            }
        }
    }

    private fun stopRunner() {
        isRunning = false
        runnerJob?.cancel()
        runnerJob = null
        activeOrder = null
        orderQueue.clear()
        appendLog("STOPPED")
    }

    private suspend fun fetchOrders(profile: ApiProfile, needed: Int): List<JSONObject> =
        withContext(Dispatchers.IO) {
            val out = mutableListOf<JSONObject>()
            repeat(needed.coerceIn(1, BATCH_SIZE)) {
                try {
                    val resp = WorkerApiClient.getOrders(profile.baseUrl, profile.apiToken, SERVICE_ID)
                    if (resp.optString("error").isNotEmpty()) {
                        val err = resp.optString("error")
                        val retry = resp.optLong("retry_after", 25L).coerceAtLeast(5L)
                        floodUntilElapsedMs = SystemClock.elapsedRealtime() + (retry + 2) * 1000L
                        withContext(Dispatchers.Main) {
                            appendLog("POLL ERR: API error: $err (retry_after=$retry)")
                            appendLog("FLOOD: Pausing /getOrders for ${retry + 2}s")
                        }
                        return@withContext out
                    }
                    val orderObj = resp.optJSONObject("order") ?: resp
                    if (orderObj.has("id") && orderObj.has("url")) {
                        out.add(orderObj)
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) { appendLog("POLL EXC: ${e.message}") }
                    return@withContext out
                }
            }
            out
        }

    private suspend fun executeSingleOrder(order: JSONObject) {
        val orderId = order.optString("id")
        val url = order.optString("url")
        val action = order.optString("action", "follow")
        activeOrder = order
        activeOrderFinished = false
        appendLog("ORDER [$orderId] ($action) -> $url")

        withContext(Dispatchers.Main) {
            webView.loadUrl(url)
        }

        val deadline = SystemClock.elapsedRealtime() + 28000L
        while (isRunning && !activeOrderFinished && SystemClock.elapsedRealtime() < deadline) {
            delay(500L)
        }

        if (!activeOrderFinished) {
            activeOrderFinished = true
            handleOrderResult(orderId, "failed", "timeout")
        }
        activeOrder = null
    }

    private fun handleOrderResult(orderId: String, status: String, reason: String) {
        val mode = modeSpinner.selectedItem?.toString() ?: "AUTO"
        appendLog("RESULT [$orderId] $mode: $status ($reason)")
        val payload = JSONObject()
            .put("order_id", orderId)
            .put("status", status)
            .put("reason", reason)
        enqueuePendingReport(payload)
        flushPendingReportsAsync()
    }

    private fun enqueuePendingReport(payload: JSONObject) {
        val arr = JSONArray(prefs.getString(KEY_PENDING_REPORTS, "[]") ?: "[]")
        arr.put(payload)
        prefs.edit().putString(KEY_PENDING_REPORTS, arr.toString()).apply()
    }

    private fun flushPendingReportsAsync() {
        val profile = currentProfile() ?: return
        val raw = prefs.getString(KEY_PENDING_REPORTS, "[]") ?: "[]"
        val arr = JSONArray(raw)
        if (arr.length() == 0) return

        scope.launch(Dispatchers.IO) {
            val remaining = JSONArray()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val ok = try {
                    WorkerApiClient.reportOrder(profile.baseUrl, profile.apiToken, item)
                } catch (_: Exception) {
                    false
                }
                if (ok) {
                    withContext(Dispatchers.Main) {
                        appendLog("SYNCED [${item.optString("order_id")}]")
                    }
                } else {
                    remaining.put(item)
                }
            }
            prefs.edit().putString(KEY_PENDING_REPORTS, remaining.toString()).apply()
        }
    }

    private fun currentProfile(): ApiProfile? {
        val idx = apiProfileSpinner.selectedItemPosition
        return if (idx in profiles.indices) profiles[idx] else profiles.firstOrNull()
    }

    private fun currentIgAccount(): String? {
        val idx = igAccountSpinner.selectedItemPosition
        return if (idx in igAccounts.indices) igAccounts[idx] else igAccounts.firstOrNull()
    }

    private fun appendLog(line: String) {
        val ts = SystemClock.elapsedRealtime() - startElapsedMs
        val entry = "[$ts] $line\n"
        logText.append(entry)
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    inner class WorkerBridge {
        @JavascriptInterface
        fun onOrderDone(orderId: String, status: String, reason: String) {
            runOnUiThread {
                if (activeOrder?.optString("id") == orderId && !activeOrderFinished) {
                    activeOrderFinished = true
                    handleOrderResult(orderId, status, reason)
                }
            }
        }
    }

    override fun onDestroy() {
        stopRunner()
        scope.cancel()
        super.onDestroy()
    }
}
