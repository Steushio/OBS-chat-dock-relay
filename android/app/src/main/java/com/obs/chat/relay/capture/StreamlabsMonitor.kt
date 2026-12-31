package com.obs.chat.relay.capture

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.gson.JsonParser
import com.obs.chat.relay.model.ChatMessage
import com.obs.chat.relay.session.AccountSessionManager
import com.obs.chat.relay.session.AccountType
import kotlinx.coroutines.*
import java.util.Collections

class StreamlabsMonitor(
    private val context: Context,
    private val sessionManager: AccountSessionManager,
    private val onAlertEvent: (ChatMessage) -> Unit,
    private val onLog: (String, String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var monitorJob: Job? = null

    private var ytWebView: WebView? = null
    private var kickWebView: WebView? = null

    private val seenEventIds = Collections.synchronizedSet(mutableSetOf<String>())
    private val initializedProfiles = Collections.synchronizedSet(mutableSetOf<String>())

    fun start() {
        if (monitorJob?.isActive == true) return
        onLog("[Streamlabs] Recent Events monitor started (YouTube + Kick)", "info")
        monitorJob = scope.launch {
            while (isActive) {
                if (sessionManager.slYtLoggedIn.value && ytWebView == null) {
                    mainHandler.post {
                        ytWebView = createMonitorWebView("persist_sl_youtube", "youtube")
                    }
                }
                if (sessionManager.slKickLoggedIn.value && kickWebView == null) {
                    mainHandler.post {
                        kickWebView = createMonitorWebView("persist_sl_kick", "kick")
                    }
                }

                mainHandler.post {
                    ytWebView?.let { pollWebView(it, "youtube") }
                    kickWebView?.let { pollWebView(it, "kick") }
                }
                delay(7000L)
            }
        }
    }

    fun stop() {
        monitorJob?.cancel()
        monitorJob = null
        mainHandler.post {
            listOfNotNull(ytWebView, kickWebView).forEach { wv ->
                try {
                    wv.stopLoading()
                    wv.loadUrl("about:blank")
                    wv.destroy()
                } catch (_: Exception) {}
            }
            ytWebView = null
            kickWebView = null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createMonitorWebView(profileName: String, defaultPlatform: String): WebView? {
        return try {
            WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.databaseEnabled = true
                settings.loadsImagesAutomatically = false
                settings.userAgentString =
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                layout(0, 0, 1280, 800)

                val cm = if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    val profile = ProfileStore.getInstance().getOrCreateProfile(profileName)
                    WebViewCompat.setProfile(this, profileName)
                    profile.cookieManager
                } else {
                    CookieManager.getInstance()
                }

                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(this, true)

                addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun onEventsJson(jsonStr: String) {
                            handleEventsPayload(jsonStr, defaultPlatform)
                        }
                    },
                    "SLRecentEventsBridge"
                )

                webChromeClient = WebChromeClient()
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (url?.contains("streamlabs.com") == true && !url.contains("/login")) {
                            pollWebView(this@apply, defaultPlatform)
                        }
                    }
                }

                loadUrl("https://streamlabs.com/dashboard#/recentevents")
            }
        } catch (e: Exception) {
            onLog("[Streamlabs] Failed to init $defaultPlatform monitor WebView: ${e.message}", "warning")
            null
        }
    }

    private fun pollWebView(wv: WebView, defaultPlatform: String) {
        val js = """
            (async function() {
                try {
                    const href = window.location.href || '';
                    if (!href.includes('streamlabs.com') || href.includes('/login')) return;

                    const endpoints = [
                        '/api/v5/slobs/recent-events',
                        '/api/v5/recent-events',
                        '/api/v5/recent-events/events'
                    ];
                    for (const ep of endpoints) {
                        try {
                            const r = await fetch(ep, { credentials: 'include' });
                            if (r.ok) {
                                const data = await r.json();
                                const list = Array.isArray(data) ? data : (data.data || data.events || data.recent_events || null);
                                if (Array.isArray(list)) {
                                    window.SLRecentEventsBridge.onEventsJson(JSON.stringify({ source: 'api', platform: '$defaultPlatform', items: list }));
                                    return;
                                }
                            }
                        } catch(e) {}
                    }

                    // DOM fallback: scrape recent events rendered on streamlabs.com/dashboard#/recentevents
                    const domNodes = Array.from(document.querySelectorAll(
                        '.recent-events__item, .event-list-item, [class*="recent-event"], .activity-item, .s-recent-events-item'
                    ));
                    if (domNodes.length > 0) {
                        const domItems = domNodes.slice(0, 20).map((el, idx) => {
                            const txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
                            const nameEl = el.querySelector('.name, .username, strong, b, [class*="name"]');
                            const name = nameEl ? nameEl.innerText.trim() : (txt.split(' ')[0] || 'Someone');
                            const lower = txt.toLowerCase();
                            let type = 'alert';
                            if (lower.includes('follow')) type = 'follow';
                            else if (lower.includes('member') || lower.includes('join') || lower.includes('sponsor')) type = 'membership';
                            else if (lower.includes('sub')) type = 'subscription';
                            else if (lower.includes('tip') || lower.includes('donat') || lower.includes('superchat') || lower.includes('super chat')) type = 'superchat';
                            else if (lower.includes('raid') || lower.includes('host')) type = 'raid';
                            return {
                                id: 'dom_' + btoa(unescape(encodeURIComponent(txt))).slice(0, 24),
                                type: type,
                                platform: '$defaultPlatform',
                                display_name: name,
                                message: txt
                            };
                        });
                        window.SLRecentEventsBridge.onEventsJson(JSON.stringify({ source: 'dom', platform: '$defaultPlatform', items: domItems }));
                    }
                } catch(e) {}
            })();
        """.trimIndent()
        wv.evaluateJavascript(js, null)
    }

    private fun handleEventsPayload(jsonStr: String, defaultPlatform: String) {
        try {
            val root = JsonParser.parseString(jsonStr).asJsonObject
            val arr = root.getAsJsonArray("items") ?: return
            val isFirstInit = !initializedProfiles.contains(defaultPlatform)

            val items = (0 until arr.size()).mapNotNull {
                if (arr[it].isJsonObject) arr[it].asJsonObject else null
            }.reversed()

            for (item in items) {
                val rawId = item.get("id")?.asString
                    ?: item.get("_id")?.asString
                    ?: item.get("hash")?.asString
                    ?: "${item.get("type")?.asString}_${item.get("name")?.asString}_${item.get("created_at")?.asString}"
                val eventId = "${defaultPlatform}_$rawId"
                if (seenEventIds.contains(eventId)) continue
                seenEventIds.add(eventId)
                if (seenEventIds.size > 500) {
                    seenEventIds.clear()
                    seenEventIds.add(eventId)
                }

                if (isFirstInit) continue

                val typeRaw = (item.get("type")?.asString ?: "").lowercase()
                val platform = (item.get("platform")?.asString ?: defaultPlatform).lowercase()
                val username = (item.get("display_name")?.asString
                    ?: item.get("name")?.asString
                    ?: item.get("from")?.asString
                    ?: "Someone").trim()
                val msgText = (item.get("message")?.asString ?: "").trim()
                val amountRaw = if (item.has("formatted_amount") && !item.get("formatted_amount").isJsonNull) {
                    item.get("formatted_amount").asString
                } else if (item.has("amount") && !item.get("amount").isJsonNull) {
                    item.get("amount").asString
                } else ""

                val mappedType = when {
                    typeRaw.contains("follow") -> "follow"
                    typeRaw.contains("sponsor") || typeRaw.contains("member") -> "membership"
                    typeRaw.contains("sub") -> "subscription"
                    typeRaw.contains("superchat") || typeRaw.contains("donation") || typeRaw.contains("tip") || typeRaw.contains("bits") -> "superchat"
                    typeRaw.contains("raid") || typeRaw.contains("host") -> "raid"
                    else -> "alert"
                }

                val displayMsg = msgText.ifBlank {
                    when (mappedType) {
                        "follow" -> if (platform == "kick") "Followed on Kick! 🎉" else "Subscribed on YouTube! 🎉"
                        "membership" -> "Joined the YouTube channel! ⭐"
                        "subscription" -> "Subscribed on ${if (platform == "kick") "Kick" else "YouTube"}! 🎉"
                        "superchat" -> "Sent ${amountRaw.ifBlank { "a tip" }}!"
                        "raid" -> "Raided the stream!"
                        else -> "New Streamlabs event!"
                    }
                }

                val alert = ChatMessage(
                    id = "sl_$eventId",
                    platform = platform,
                    type = mappedType,
                    username = username,
                    message = displayMsg,
                    amount = amountRaw.ifBlank { null },
                    timestamp = System.currentTimeMillis()
                )
                onLog("🎉 [Streamlabs $platform] $typeRaw from $username ${amountRaw.ifBlank { "" }}", "success")
                onAlertEvent(alert)
            }

            if (isFirstInit) {
                initializedProfiles.add(defaultPlatform)
                onLog("[Streamlabs] Synced ${items.size} recent events for $defaultPlatform (listening for new alerts)", "info")
            }
        } catch (_: Exception) {}
    }
}
