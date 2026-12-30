package com.obs.chat.relay.capture

import com.google.gson.JsonParser
import com.obs.chat.relay.model.ChatMessage
import com.obs.chat.relay.session.AccountSessionManager
import com.obs.chat.relay.session.AccountType
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Collections
import java.util.concurrent.TimeUnit

class StreamElementsMonitor(
    private val sessionManager: AccountSessionManager,
    private val onAlertEvent: (ChatMessage) -> Unit,
    private val onLog: (String, String) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var pollJob: Job? = null

    private val channelIdCache = mutableMapOf<AccountType, String>()
    private val seenEventIds = Collections.synchronizedSet(mutableSetOf<String>())
    private val initializedChannels = Collections.synchronizedSet(mutableSetOf<String>())

    fun start() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            onLog("[StreamElements] Recent Events monitor started (YouTube + Kick)", "info")
            while (isActive) {
                try {
                    if (sessionManager.seYtLoggedIn.value) {
                        pollAccount(AccountType.SE_YOUTUBE, "youtube")
                    }
                    if (sessionManager.seKickLoggedIn.value) {
                        pollAccount(AccountType.SE_KICK, "kick")
                    }
                } catch (e: Exception) {
                    onLog("[StreamElements] Poll error: ${e.message}", "warning")
                }
                delay(8000L)
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
    }

    private fun pollAccount(type: AccountType, defaultPlatform: String) {
        val token = sessionManager.getSeToken(type).trim()
        if (token.isBlank()) return

        // Only Bearer JWT tokens work with kappa/v2 API
        val isJwt = token.startsWith("eyJ")
        if (!isJwt) return

        val channelId = channelIdCache[type] ?: fetchChannelId(type, token) ?: return

        val url = "https://api.streamelements.com/kappa/v2/activities/$channelId?limit=15"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                if (resp.code == 401) {
                    onLog("[StreamElements] Session expired for ${type.name}. Please re-login in Settings.", "warning")
                    channelIdCache.remove(type)
                }
                return
            }

            val body = resp.body?.string() ?: return
            val arr = JsonParser.parseString(body).asJsonArray
            val isFirstInit = !initializedChannels.contains(channelId)

            // Process oldest-to-newest so alerts fire in chronological order
            val items = (0 until arr.size()).map { arr[it].asJsonObject }.reversed()
            for (item in items) {
                val id = item.get("_id")?.asString ?: continue
                if (seenEventIds.contains(id)) continue
                seenEventIds.add(id)
                if (seenEventIds.size > 500) {
                    seenEventIds.clear()
                    seenEventIds.add(id)
                }

                if (isFirstInit) continue // Baseline existing history without replaying old alerts

                val eventTypeRaw = item.get("type")?.asString?.lowercase() ?: continue
                val provider = item.get("provider")?.asString?.lowercase()?.ifBlank { defaultPlatform } ?: defaultPlatform
                val dataObj = item.getAsJsonObject("data") ?: continue

                val username = (dataObj.get("displayName")?.asString
                    ?: dataObj.get("username")?.asString
                    ?: "Someone").trim()
                val msgText = dataObj.get("message")?.asString?.trim() ?: ""
                val amountNum = if (dataObj.has("amount") && !dataObj.get("amount").isJsonNull) {
                    dataObj.get("amount").asString
                } else ""
                val currency = dataObj.get("currency")?.asString ?: "$"

                val mappedType = when (eventTypeRaw) {
                    "follow" -> "follow"
                    "subscriber", "sub", "sponsor" -> if (provider == "youtube") "membership" else "subscription"
                    "tip", "superchat", "cheer" -> "superchat"
                    "raid", "host" -> "alert"
                    else -> "alert"
                }

                val displayAmount = when {
                    eventTypeRaw == "follow" -> null
                    eventTypeRaw == "subscriber" || eventTypeRaw == "sub" || eventTypeRaw == "sponsor" -> {
                        val gifted = dataObj.get("gifted")?.asBoolean ?: false
                        val months = amountNum.ifBlank { "1" }
                        if (gifted) "Gifted Sub" else "$months mo"
                    }
                    amountNum.isNotBlank() -> "$currency$amountNum"
                    else -> null
                }

                val displayMsg = msgText.ifBlank {
                    when (eventTypeRaw) {
                        "follow" -> "Followed the channel! 🎉"
                        "subscriber", "sub", "sponsor" -> if (provider == "youtube") "New YouTube Member / Subscriber! ⭐" else "Subscribed to the channel! 🎉"
                        "tip", "superchat" -> "Sent a tip!"
                        "raid" -> "Raided the stream!"
                        else -> "New StreamElements event!"
                    }
                }

                val alert = ChatMessage(
                    id = "se_$id",
                    platform = provider,
                    type = mappedType,
                    username = username,
                    message = displayMsg,
                    amount = displayAmount,
                    timestamp = System.currentTimeMillis()
                )
                onLog("🎉 [StreamElements $provider] $eventTypeRaw from $username ${displayAmount ?: ""}", "success")
                onAlertEvent(alert)
            }

            if (isFirstInit) {
                initializedChannels.add(channelId)
                onLog("[StreamElements] Synced ${items.size} recent events for $defaultPlatform (listening for new alerts)", "info")
            }
        }
    }

    private fun fetchChannelId(type: AccountType, token: String): String? {
        return try {
            val req = Request.Builder()
                .url("https://api.streamelements.com/kappa/v2/channels/me")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val obj = JsonParser.parseString(body).asJsonObject
                val id = obj.get("_id")?.asString ?: return null
                channelIdCache[type] = id
                id
            }
        } catch (_: Exception) {
            null
        }
    }
}
