package com.prsocial.worker

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class WorkerApiClient(private val config: WorkerConfig) {

    private fun baseUrl(): String = config.apiUrl.trim().trimEnd('/')
    private fun encToken(): String = URLEncoder.encode(config.apiKey.trim(), "UTF-8")

    private fun serviceIdForMode(): Int = when (config.actionMode) {
        OrderAction.LIKE -> 2
        OrderAction.AUTO, OrderAction.FOLLOW, OrderAction.FOLLOW_AND_LIKE -> 1
    }

    fun verifyApi(): Result<String> = runCatching {
        val body = JSONObject().apply {
            put("service_id", serviceIdForMode())
            put("count", 1)
        }.toString()
        val raw = request("POST", "/getOrders?api_token=${encToken()}", body)
        "POST /getOrders -> $raw"
    }

    fun fetchOrders(count: Int = 20): Result<List<WorkerOrder>> = runCatching {
        val safeCount = count.coerceIn(1, 200)
        val body = JSONObject().apply {
            put("service_id", serviceIdForMode())
            put("count", safeCount)
        }.toString()
        val raw = request("POST", "/getOrders?api_token=${encToken()}", body)
        val root = JSONObject(raw)

        val skippedSummary = buildSkippedSummary(root.optJSONArray("skipped"))
        if (root.has("error")) {
            val retryAfter = root.optLong("retry_after", 60L)
            val errMsg = buildString {
                append("API error: ${root.opt("error")} (retry_after=$retryAfter)")
                if (skippedSummary.isNotBlank()) append(" skipped=$skippedSummary")
            }
            error(errMsg)
        }

        val orders = root.optJSONArray("orders") ?: return@runCatching emptyList()
        val fallbackAcc = config.activeIgUsername.ifBlank { "sharaf_khan_xi" }
        val result = mutableListOf<WorkerOrder>()

        for (i in 0 until orders.length()) {
            val obj = orders.optJSONObject(i) ?: continue
            val oid = obj.optString("order_id", obj.optString("id", ""))
            val url = obj.optString("url", obj.optString("target_url", ""))
            val acc = obj.optString("account", fallbackAcc)
            if (oid.isBlank() || url.isBlank()) continue

            val isPostUrl = url.contains("/p/") || url.contains("/reel/") || url.contains("/reels/") || url.contains("/tv/")
            if (config.actionMode == OrderAction.LIKE && !isPostUrl) {
                runCatching { ignoreOrder(oid, acc) }
                continue
            }

            val effectiveAction = when (config.actionMode) {
                OrderAction.AUTO -> if (isPostUrl) OrderAction.LIKE else OrderAction.FOLLOW
                else -> config.actionMode
            }

            result.add(
                WorkerOrder(
                    id = oid,
                    targetUrl = url,
                    action = effectiveAction,
                    igUsername = acc
                )
            )
        }

        if (result.isEmpty() && skippedSummary.isNotBlank()) {
            error("account_limit skipped=$skippedSummary")
        }
        result
    }

    fun fetchNextOrder(): Result<WorkerOrder?> = fetchOrders(1).map { it.firstOrNull() }

    private fun buildSkippedSummary(skipped: JSONArray?): String {
        if (skipped == null || skipped.length() == 0) return ""
        val parts = mutableListOf<String>()
        for (i in 0 until skipped.length()) {
            val item = skipped.optJSONObject(i) ?: continue
            val acc = item.optString("account").trim()
            val retry = item.optLong("retry_after", 0L)
            if (acc.isNotBlank() && retry > 0L) {
                parts.add("account=$acc:retry_after=$retry")
            }
        }
        return parts.joinToString(",")
    }

    fun completeOrder(payload: OrderCompletionPayload): Result<String> = runCatching {
        val acc = payload.igUsername.ifBlank { config.activeIgUsername.ifBlank { "sharaf_khan_xi" } }
        when (payload.status.lowercase()) {
            "completed" -> {
                val item = JSONObject().apply {
                    put("order_id", payload.orderId)
                    put("account", acc)
                }
                val body = JSONObject().apply {
                    put("reports", JSONArray().put(item))
                }.toString()
                request("POST", "/report?api_token=${encToken()}", body)
            }
            "skipped" -> ignoreOrder(payload.orderId, acc)
            else -> "skipped_report (status=${payload.status})"
        }
    }

    fun ignoreOrder(orderId: String, accountIdentity: String): String {
        val encOid = URLEncoder.encode(orderId, "UTF-8")
        val encAcc = URLEncoder.encode(accountIdentity, "UTF-8")
        return request("GET", "/ignore?api_token=${encToken()}&order_id=$encOid&account_identity=$encAcc", null)
    }

    fun cancelOrder(orderId: String, accountIdentity: String): String {
        val encOid = URLEncoder.encode(orderId, "UTF-8")
        val encAcc = URLEncoder.encode(accountIdentity, "UTF-8")
        return request("GET", "/cancel?api_token=${encToken()}&order_id=$encOid&account_identity=$encAcc", null)
    }

    private fun request(method: String, pathAndQuery: String, jsonBody: String?): String {
        val conn = (URL(baseUrl() + pathAndQuery).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15000
            readTimeout = 20000
            doInput = true
            setRequestProperty("Accept", "application/json")
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                OutputStreamWriter(outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(jsonBody)
                    writer.flush()
                }
            }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = if (stream != null) {
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
        } else {
            ""
        }
        conn.disconnect()
        if (code !in 200..299) error("HTTP $code: $text")
        return text
    }
}
