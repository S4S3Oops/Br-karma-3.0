package com.prsocial.worker

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

class SavedApiStore(private val prefs: SharedPreferences) {

    fun loadAll(): List<SavedApiProfile> {
        val raw = prefs.getString("saved_apis", null)
        if (raw == null) {
            val legacyUrl = prefs.getString("api_url", "").orEmpty().trim()
            val legacyKey = prefs.getString("api_key", "").orEmpty().trim()
            if (legacyUrl.isNotEmpty() || legacyKey.isNotEmpty()) {
                val initial = listOf(SavedApiProfile("Default", legacyUrl, legacyKey))
                saveAll(initial)
                return initial
            }
            return emptyList()
        }

        val arr = JSONArray(raw)
        val out = mutableListOf<SavedApiProfile>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            out.add(
                SavedApiProfile(
                    label = obj.optString("label", "API ${i + 1}"),
                    apiUrl = obj.optString("api_url", ""),
                    apiKey = obj.optString("api_key", "")
                )
            )
        }
        return out
    }

    fun upsert(profile: SavedApiProfile): List<SavedApiProfile> {
        val current = loadAll().toMutableList()
        val idx = current.indexOfFirst {
            it.apiUrl.equals(profile.apiUrl, ignoreCase = true) ||
                it.label.equals(profile.label, ignoreCase = true)
        }
        if (idx >= 0) current[idx] = profile else current.add(profile)
        saveAll(current)
        return current
    }

    fun deleteAt(index: Int): List<SavedApiProfile> {
        val current = loadAll().toMutableList()
        if (index in current.indices) {
            current.removeAt(index)
            saveAll(current)
        }
        return current
    }

    fun setSelectedIndex(index: Int) {
        prefs.edit().putInt("selected_api_idx", index).apply()
    }

    fun getSelectedIndex(size: Int): Int {
        if (size <= 0) return -1
        return prefs.getInt("selected_api_idx", 0).coerceIn(0, size - 1)
    }

    private fun saveAll(list: List<SavedApiProfile>) {
        val arr = JSONArray()
        list.forEach { p ->
            arr.put(
                JSONObject().apply {
                    put("label", p.label)
                    put("api_url", p.apiUrl)
                    put("api_key", p.apiKey)
                }
            )
        }
        prefs.edit().putString("saved_apis", arr.toString()).apply()
    }
}
