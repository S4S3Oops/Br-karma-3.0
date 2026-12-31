package com.prsocial.worker

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Rational
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private enum class OrderFetchMode {
        SINGLE,
        BATCH
    }

    private companion object {
        const val BATCH_TARGET_SIZE = 3
        const val ORDER_TIMEOUT_MS = 42000L
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("pr_worker_prefs", MODE_PRIVATE) }
    private val apiStore by lazy { SavedApiStore(prefs) }

    private val logHistory = StringBuilder()
    private val orderQueue = ArrayDeque<WorkerOrder>()
    private val queuedOrSeenIds = LinkedHashSet<String>()

    private var logDialog: AlertDialog? = null
    private var logDialogText: EditText? = null

    private lateinit var controlsPanel: LinearLayout
    private lateinit var detailFormPanel: LinearLayout
    private lateinit var togglePanelBtn: Button
    private lateinit var logScroll: ScrollView
    private lateinit var apiLabelBox: EditText
    private lateinit var apiUrlBox: EditText
    private lateinit var apiKeyBox: EditText
    private lateinit var savedApiSpinner: Spinner
    private lateinit var igUsernameBox: EditText
    private lateinit var igAccountSpinner: Spinner
    private lateinit var fetchModeSpinner: Spinner
    private lateinit var actionSpinner: Spinner
    private lateinit var logView: TextView
    private lateinit var webView: WebView

    private var savedApis: List<SavedApiProfile> = emptyList()
    private var isRunning = false
    private var isBusy = false
    private var isFetchingBatch = false
    private var isControlsExpanded = true
    private var pollCooldownUntilMs = 0L
    private var activeOrder: WorkerOrder? = null
    private var timeoutRunnable: Runnable? = null

    private val pollLoop = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val now = System.currentTimeMillis()
            val fetchMode = currentFetchMode()
            val targetQueueSize = if (fetchMode == OrderFetchMode.BATCH) BATCH_TARGET_SIZE else 1

            if (!isFetchingBatch && orderQueue.size < targetQueueSize && now >= pollCooldownUntilMs) {
                fillOrderQueue(targetQueueSize - orderQueue.size, fetchMode)
            }

            if (!isBusy && orderQueue.isNotEmpty()) {
                val nextOrder = orderQueue.removeFirst()
                runOrder(nextOrder)
            }

            handler.postDelayed(this, 6000L)
        }
    }

    inner class WorkerBridge {
        @JavascriptInterface
        fun onOrderCompleted(rawJson: String) {
            handler.post {
                timeoutRunnable?.let { handler.removeCallbacks(it) }
                val json = JSONObject(rawJson)
                val order = activeOrder
                val payload = OrderCompletionPayload(
                    orderId = json.optString("order_id", order?.id ?: ""),
                    igUsername = json.optString("ig_username", order?.igUsername ?: ""),
                    action = json.optString("action", order?.action?.apiValue ?: "auto"),
                    targetUrl = json.optString("target_url", order?.targetUrl ?: ""),
                    finalUrl = json.optString("final_url", webView.url ?: ""),
                    status = json.optString("status", "failed"),
                    reason = json.optString("reason", "unknown"),
                    completedAt = json.optLong("completed_at", System.currentTimeMillis())
                )
                log("RESULT [${payload.orderId}] ${payload.action}: ${payload.status} (${payload.reason})")
                postCompletion(payload)
            }
        }
    }

    private fun darkSpinnerAdapter(items: List<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                v.setTextColor(Color.WHITE)
                v.setBackgroundColor(Color.parseColor("#131C2A"))
                v.setPadding(16, 14, 16, 14)
                v.maxLines = 1
                v.ellipsize = TextUtils.TruncateAt.END
                return v
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getDropDownView(position, convertView, parent) as TextView
                v.setTextColor(Color.WHITE)
                v.setBackgroundColor(Color.parseColor("#1B2638"))
                v.setPadding(20, 18, 20, 18)
                return v
            }
        }.also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
    }

    private fun styleInput(box: EditText, hintText: String, singleLine: Boolean = true) {
        box.hint = hintText
        box.setSingleLine(singleLine)
        box.setTextColor(Color.WHITE)
        box.setHintTextColor(Color.parseColor("#8A99B0"))
        box.setBackgroundColor(Color.parseColor("#131C2A"))
        box.setPadding(16, 12, 16, 12)
        box.textSize = 13f
    }

    private fun styleButton(btn: Button, label: String, bgHex: String, weight: Float = 1f) {
        btn.text = label
        btn.maxLines = 1
        btn.textSize = 11f
        btn.setTextColor(Color.WHITE)
        btn.setBackgroundColor(Color.parseColor(bgHex))
        btn.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
            setMargins(4, 4, 4, 4)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1018"))
            setPadding(10, 10, 10, 10)
        }

        controlsPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        detailFormPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        apiLabelBox = EditText(this).also { styleInput(it, "API Label (e.g. sharaf khan)") }
        apiUrlBox = EditText(this).also {
            styleInput(it, "API Base URL (e.g. https://api.pr.social/api/v1)")
            it.setText(prefs.getString("api_url", ""))
        }
        apiKeyBox = EditText(this).also {
            styleInput(it, "API Key / Token", singleLine = false)
            it.maxLines = 2
            it.setText(prefs.getString("api_key", ""))
        }

        detailFormPanel.addView(apiLabelBox)
        detailFormPanel.addView(apiUrlBox)
        detailFormPanel.addView(apiKeyBox)

        savedApiSpinner = Spinner(this).apply {
            setBackgroundColor(Color.parseColor("#131C2A"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 6, 0, 6) }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val item = savedApis.getOrNull(position) ?: return
                    apiStore.setSelectedIndex(position)
                    applySavedApi(item)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        detailFormPanel.addView(savedApiSpinner)

        val apiRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val saveVerifyBtn = Button(this).also {
            styleButton(it, "SAVE & VERIFY", "#1D4ED8", 1.5f)
            it.setOnClickListener {
                saveCurrentApi()
                saveAndVerifyApi()
            }
        }
        val deleteApiBtn = Button(this).also {
            styleButton(it, "DEL API", "#7F1D1D", 0.8f)
            it.setOnClickListener { deleteSelectedApi() }
        }
        apiRow.addView(saveVerifyBtn)
        apiRow.addView(deleteApiBtn)
        detailFormPanel.addView(apiRow)

        val igRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        igUsernameBox = EditText(this).also {
            styleInput(it, "IG Username")
            it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 4, 4, 4)
            }
        }
        val addIgBtn = Button(this).also {
            styleButton(it, "ADD IG", "#334155", 0.45f)
            it.setOnClickListener { addIgUsername() }
        }
        val delIgBtn = Button(this).also {
            styleButton(it, "DEL IG", "#7F1D1D", 0.45f)
            it.setOnClickListener { deleteSelectedIgUsername() }
        }
        igRow.addView(igUsernameBox)
        igRow.addView(addIgBtn)
        igRow.addView(delIgBtn)
        detailFormPanel.addView(igRow)

        val spinRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        igAccountSpinner = Spinner(this).apply {
            setBackgroundColor(Color.parseColor("#131C2A"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 4, 4, 4)
            }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    prefs.edit().putInt("ig_idx", position).apply()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        fetchModeSpinner = Spinner(this).apply {
            setBackgroundColor(Color.parseColor("#131C2A"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.72f).apply {
                setMargins(0, 4, 4, 4)
            }
            adapter = darkSpinnerAdapter(OrderFetchMode.entries.map { it.name })
            val savedFetchIdx = prefs.getInt("fetch_mode_idx", OrderFetchMode.BATCH.ordinal)
                .coerceIn(0, OrderFetchMode.entries.lastIndex)
            setSelection(savedFetchIdx, false)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    prefs.edit().putInt("fetch_mode_idx", position).apply()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        actionSpinner = Spinner(this).apply {
            setBackgroundColor(Color.parseColor("#131C2A"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f).apply {
                setMargins(0, 4, 0, 4)
            }
            adapter = darkSpinnerAdapter(OrderAction.entries.map { it.name })
            setSelection(prefs.getInt("action_idx", 0).coerceIn(0, OrderAction.entries.lastIndex))
        }
        spinRow.addView(igAccountSpinner)
        spinRow.addView(fetchModeSpinner)
        spinRow.addView(actionSpinner)
        detailFormPanel.addView(spinRow)
        reloadIgSpinner()

        controlsPanel.addView(detailFormPanel)

        val btnRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val startBtn = Button(this).also { styleButton(it, "START", "#15803D", 1f); it.setOnClickListener { startWorker() } }
        val stopBtn = Button(this).also { styleButton(it, "STOP", "#B91C1C", 1f); it.setOnClickListener { stopWorker() } }
        val pipBtn = Button(this).also { styleButton(it, "PIP", "#334155", 0.8f); it.setOnClickListener { enterPipMode() } }
        val logsBtn = Button(this).also { styleButton(it, "LOGS", "#334155", 0.8f); it.setOnClickListener { showLogsDialog() } }
        btnRow1.addView(startBtn)
        btnRow1.addView(stopBtn)
        btnRow1.addView(pipBtn)
        btnRow1.addView(logsBtn)
        controlsPanel.addView(btnRow1)

        val btnRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val igLoginBtn = Button(this).also {
            styleButton(it, "IG LOGIN", "#7C3AED", 1.2f)
            it.setOnClickListener {
                log("IG: Opening instagram.com for login...")
                webView.loadUrl("https://www.instagram.com/")
            }
        }
        togglePanelBtn = Button(this).also {
            styleButton(it, "HIDE FORM", "#1E293B", 1f)
            it.setOnClickListener { toggleControlsForm() }
        }
        btnRow2.addView(igLoginBtn)
        btnRow2.addView(togglePanelBtn)
        controlsPanel.addView(btnRow2)

        logView = TextView(this).apply {
            setBackgroundColor(Color.parseColor("#05080D"))
            setTextColor(Color.parseColor("#4ADE80"))
            textSize = 11f
            setPadding(10, 8, 10, 8)
        }
        logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 115).apply {
                setMargins(0, 6, 0, 6)
            }
            addView(logView)
        }
        controlsPanel.addView(logScroll)
        root.addView(controlsPanel)

        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = settings.userAgentString.replace("; wv", "")
            addJavascriptInterface(WorkerBridge(), "AndroidBridge")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (url != null) {
                        log("WEB: Loaded $url")
                        val order = activeOrder
                        if (order != null && url.contains("instagram.com", ignoreCase = true)) {
                            injectScript(order)
                        }
                    }
                }
            }
        }
        root.addView(webView)

        setContentView(root)
        reloadSavedApis(selectSaved = true)
        updatePipParams()
        log("INIT: Ready. SINGLE/BATCH + ADD/DEL IG enabled.")
    }

    private fun currentFetchMode(): OrderFetchMode {
        val idx = fetchModeSpinner.selectedItemPosition.coerceIn(0, OrderFetchMode.entries.lastIndex)
        return OrderFetchMode.entries[idx]
    }

    private fun toggleControlsForm() {
        isControlsExpanded = !isControlsExpanded
        detailFormPanel.visibility = if (isControlsExpanded) View.VISIBLE else View.GONE
        togglePanelBtn.text = if (isControlsExpanded) "HIDE FORM" else "SHOW FORM"
    }

    private fun showLogsDialog() {
        val content = EditText(this).apply {
            setText(if (logHistory.isNotEmpty()) logHistory.toString() else "No logs yet.")
            isFocusable = false
            isClickable = true
            setTextIsSelectable(true)
            textSize = 11f
            setBackgroundColor(Color.parseColor("#05080D"))
            setTextColor(Color.parseColor("#4ADE80"))
            setPadding(20, 20, 20, 20)
        }
        logDialogText = content

        val scroll = ScrollView(this).apply {
            addView(content)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        logDialog?.dismiss()
        logDialog = AlertDialog.Builder(this)
            .setTitle("Worker Logs")
            .setView(scroll)
            .setPositiveButton("Copy") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("PR Worker Logs", logHistory.toString()))
                Toast.makeText(this, "Logs copied", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Clear") { _, _ ->
                logHistory.clear()
                logView.text = ""
                logDialogText?.setText("Logs cleared.")
            }
            .setNegativeButton("Close", null)
            .setOnDismissListener { logDialogText = null }
            .show()
    }

    private fun reloadSavedApis(selectSaved: Boolean) {
        savedApis = apiStore.loadAll()
        val labels = savedApis.map { "${it.label} (${it.apiUrl.removePrefix("https://")})" }
        savedApiSpinner.adapter = darkSpinnerAdapter(labels)
        val idx = apiStore.getSelectedIndex(savedApis.size)
        if (idx >= 0) {
            savedApiSpinner.setSelection(idx, false)
            if (selectSaved) applySavedApi(savedApis[idx])
        }
    }

    private fun applySavedApi(profile: SavedApiProfile) {
        apiLabelBox.setText(profile.label)
        apiUrlBox.setText(profile.apiUrl)
        apiKeyBox.setText(profile.apiKey)
        prefs.edit()
            .putString("api_url", profile.apiUrl)
            .putString("api_key", profile.apiKey)
            .apply()
    }

    private fun saveCurrentApi() {
        val url = apiUrlBox.text.toString().trim()
        val key = apiKeyBox.text.toString().trim()
        if (url.isBlank() || key.isBlank()) {
            log("ERR: API URL & Key required to save")
            return
        }
        val rawLabel = apiLabelBox.text.toString().trim()
        val label = if (rawLabel.isNotBlank()) rawLabel else url.removePrefix("https://").substringBefore("/")
        val updated = apiStore.upsert(SavedApiProfile(label, url, key))
        val newIdx = updated.indexOfFirst { it.apiUrl == url && it.label == label }.coerceAtLeast(0)
        apiStore.setSelectedIndex(newIdx)
        prefs.edit().putString("api_url", url).putString("api_key", key).apply()
        reloadSavedApis(selectSaved = false)
        savedApiSpinner.setSelection(newIdx)
        log("API SAVED: $label")
    }

    private fun deleteSelectedApi() {
        val idx = savedApiSpinner.selectedItemPosition
        if (idx !in savedApis.indices) return
        val removed = savedApis[idx]
        apiStore.deleteAt(idx)
        reloadSavedApis(selectSaved = true)
        log("API DELETED: ${removed.label}")
    }

    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            setPictureInPictureParams(
                PictureInPictureParams.Builder().setAspectRatio(Rational(9, 16)).build()
            )
        }
    }

    private fun enterPipMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            enterPictureInPictureMode(
                PictureInPictureParams.Builder().setAspectRatio(Rational(9, 16)).build()
            )
        } else {
            Toast.makeText(this, "Android 8.0+ lagbe PiP er jonno", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (isRunning && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            enterPipMode()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        controlsPanel.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        webView.onResume()
        webView.resumeTimers()
    }

    private fun readConfig(): WorkerConfig {
        val idx = actionSpinner.selectedItemPosition.coerceIn(0, OrderAction.entries.lastIndex)
        prefs.edit().putInt("action_idx", idx).apply()
        return WorkerConfig(
            apiUrl = apiUrlBox.text.toString().trim(),
            apiKey = apiKeyBox.text.toString().trim(),
            activeIgUsername = (igAccountSpinner.selectedItem as? String).orEmpty(),
            actionMode = OrderAction.entries[idx]
        )
    }

    private fun saveAndVerifyApi() {
        val cfg = readConfig()
        if (cfg.apiUrl.isBlank() || cfg.apiKey.isBlank()) {
            log("ERR: API URL & Key required")
            return
        }
        prefs.edit().putString("api_url", cfg.apiUrl).putString("api_key", cfg.apiKey).apply()
        log("AUTH: Checking ${cfg.apiUrl} ...")
        executor.execute {
            val res = WorkerApiClient(cfg).verifyApi()
            handler.post {
                res.onSuccess { log("AUTH OK: $it") }
                    .onFailure { log("AUTH FAIL: ${it.message}") }
            }
        }
    }

    private fun addIgUsername() {
        val u = igUsernameBox.text.toString().trim().removePrefix("@")
        if (u.isBlank()) return
        val arr = JSONArray(prefs.getString("ig_users", "[]"))
        val existing = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val item = arr.optString(i).trim()
            if (item.isNotEmpty()) existing.add(item)
        }
        if (!existing.contains(u)) {
            existing.add(u)
        }
        prefs.edit()
            .putString("ig_users", JSONArray(existing).toString())
            .putInt("ig_idx", existing.indexOf(u).coerceAtLeast(0))
            .apply()
        igUsernameBox.setText("")
        reloadIgSpinner()
        log("IG ADDED: @$u")
    }

    private fun deleteSelectedIgUsername() {
        val arr = JSONArray(prefs.getString("ig_users", "[]"))
        val list = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val item = arr.optString(i).trim()
            if (item.isNotEmpty()) list.add(item)
        }
        val idx = igAccountSpinner.selectedItemPosition
        if (idx !in list.indices) {
            Toast.makeText(this, "Delete korar moto IG nai", Toast.LENGTH_SHORT).show()
            return
        }
        val removed = list.removeAt(idx)
        val nextIdx = if (list.isEmpty()) 0 else idx.coerceAtMost(list.lastIndex)
        prefs.edit()
            .putString("ig_users", JSONArray(list).toString())
            .putInt("ig_idx", nextIdx)
            .apply()
        reloadIgSpinner()
        log("IG DELETED: @$removed")
    }

    private fun reloadIgSpinner() {
        val arr = JSONArray(prefs.getString("ig_users", "[]"))
        val list = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val item = arr.optString(i).trim()
            if (item.isNotEmpty()) list.add(item)
        }
        igAccountSpinner.adapter = darkSpinnerAdapter(list)
        if (list.isNotEmpty()) {
            val idx = prefs.getInt("ig_idx", 0).coerceIn(0, list.lastIndex)
            igAccountSpinner.setSelection(idx, false)
        }
    }

    private fun startWorker() {
        val cfg = readConfig()
        if (cfg.apiUrl.isBlank() || cfg.apiKey.isBlank()) {
            log("ERR: Enter API URL & Key first")
            return
        }
        val fetchMode = currentFetchMode()
        isRunning = true
        pollCooldownUntilMs = 0L
        updatePipParams()
        log("STARTED | fetch=${fetchMode.name} | mode=${cfg.actionMode.name} | ig=${cfg.activeIgUsername}")
        handler.removeCallbacks(pollLoop)
        handler.post(pollLoop)
    }

    private fun stopWorker() {
        isRunning = false
        isFetchingBatch = false
        handler.removeCallbacks(pollLoop)
        timeoutRunnable?.let { handler.removeCallbacks(it) }
        orderQueue.clear()
        queuedOrSeenIds.clear()
        activeOrder = null
        isBusy = false
        log("STOPPED")
    }

    private fun fillOrderQueue(needed: Int, fetchMode: OrderFetchMode) {
        if (needed <= 0) return
        val cfg = readConfig()
        isFetchingBatch = true
        executor.execute {
            flushPendingReports(cfg)
            val client = WorkerApiClient(cfg)
            val fetched = mutableListOf<WorkerOrder>()
            var floodWaitMs: Long? = null
            var errorMsg: String? = null

            for (i in 0 until needed) {
                if (!isRunning) break
                val res = client.fetchNextOrder()
                res.onSuccess { order ->
                    if (order != null) fetched.add(order)
                }.onFailure { err ->
                    val msg = err.message.orEmpty()
                    errorMsg = msg
                    val retrySec = Regex("retry_after=([0-9]+)").find(msg)?.groupValues?.getOrNull(1)?.toLongOrNull()
                    if (msg.contains("flood", ignoreCase = true) || retrySec != null) {
                        floodWaitMs = ((retrySec ?: 30L) + 2L) * 1000L
                    }
                }
                if (floodWaitMs != null) break
            }

            handler.post {
                isFetchingBatch = false
                if (!isRunning) return@post

                var added = 0
                for (order in fetched) {
                    if (order.id.isBlank() || queuedOrSeenIds.add(order.id)) {
                        orderQueue.addLast(order)
                        added++
                    }
                }
                if (added > 0) {
                    log("${fetchMode.name} QUEUE: +$added (total=${orderQueue.size})")
                }

                val waitMs = floodWaitMs
                if (waitMs != null) {
                    pollCooldownUntilMs = System.currentTimeMillis() + waitMs
                    log("POLL ERR: ${errorMsg.orEmpty()}")
                    log("FLOOD: Pausing /getOrders for ${waitMs / 1000L}s")
                } else if (errorMsg != null && added == 0) {
                    log("POLL ERR: ${errorMsg.orEmpty()}")
                }

                if (!isBusy && orderQueue.isNotEmpty()) {
                    val nextOrder = orderQueue.removeFirst()
                    runOrder(nextOrder)
                }
            }
        }
    }

    private fun runOrder(order: WorkerOrder) {
        isBusy = true
        activeOrder = order
        log("ORDER [${order.id}] (${order.action.apiValue}) -> ${order.targetUrl}")
        webView.loadUrl(order.targetUrl)

        timeoutRunnable = Runnable {
            if (!isBusy) return@Runnable
            postCompletion(
                OrderCompletionPayload(
                    orderId = order.id,
                    igUsername = order.igUsername,
                    action = order.action.apiValue,
                    targetUrl = order.targetUrl,
                    finalUrl = webView.url ?: order.targetUrl,
                    status = "timeout",
                    reason = "order_timeout",
                    completedAt = System.currentTimeMillis()
                )
            )
        }
        handler.postDelayed(timeoutRunnable!!, ORDER_TIMEOUT_MS)
    }

    private fun injectScript(order: WorkerOrder) {
        val code = try {
            assets.open("ig_action_worker.js").bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            log("ERR: ig_action_worker.js missing in assets/")
            return
        }
        val cfgJson = JSONObject().apply {
            put("orderId", order.id)
            put("igUsername", order.igUsername)
            put("targetUrl", order.targetUrl)
            put("action", order.action.apiValue)
            put("upperMaxY", 640)
            put("waitMs", 24000)
            put("confirmMs", 10000)
        }.toString()

        webView.evaluateJavascript("window.__PR_ORDER_CFG__ = $cfgJson;", null)
        webView.evaluateJavascript(code, null)
        log("JS: Injected worker for order [${order.id}]")
    }

    private fun queuePendingReport(payload: OrderCompletionPayload) {
        if (payload.status != "completed") return
        val arr = JSONArray(prefs.getString("pending_reports", "[]"))
        arr.put(
            JSONObject().apply {
                put("order_id", payload.orderId)
                put("account", payload.igUsername.ifBlank { readConfig().activeIgUsername })
            }
        )
        prefs.edit().putString("pending_reports", arr.toString()).apply()
    }

    private fun flushPendingReports(cfg: WorkerConfig) {
        val raw = prefs.getString("pending_reports", "[]") ?: "[]"
        val arr = JSONArray(raw)
        if (arr.length() == 0) return
        val client = WorkerApiClient(cfg)
        val remaining = JSONArray()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val payload = OrderCompletionPayload(
                orderId = item.optString("order_id"),
                igUsername = item.optString("account"),
                action = "follow",
                targetUrl = "",
                finalUrl = "",
                status = "completed",
                reason = "retry_queue",
                completedAt = System.currentTimeMillis()
            )
            if (client.completeOrder(payload).isFailure) {
                remaining.put(item)
            }
        }
        prefs.edit().putString("pending_reports", remaining.toString()).apply()
    }

    private fun postCompletion(payload: OrderCompletionPayload) {
        val cfg = readConfig()
        executor.execute {
            val res = WorkerApiClient(cfg).completeOrder(payload)
            handler.post {
                res.onSuccess { log("SYNCED [${payload.orderId}]") }
                    .onFailure { err ->
                        queuePendingReport(payload)
                        log("SYNC FAIL (queued): ${err.message}")
                    }
                activeOrder = null
                isBusy = false
                CookieManager.getInstance().flush()
                if (isRunning && orderQueue.isNotEmpty()) {
                    val nextOrder = orderQueue.removeFirst()
                    runOrder(nextOrder)
                }
            }
        }
    }

    private fun log(msg: String) {
        val line = "[${System.currentTimeMillis() % 100000}] $msg\n"
        logHistory.append(line)
        if (logHistory.length > 60000) {
            logHistory.delete(0, logHistory.length - 40000)
        }
        logView.append(line)
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        logDialogText?.setText(logHistory.toString())
    }

    override fun onStop() {
        super.onStop()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        stopWorker()
        executor.shutdown()
        super.onDestroy()
    }
}
