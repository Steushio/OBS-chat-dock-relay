package com.obs.chat.relay.valorant

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class ValoTrakMatchPhase(val label: String) {
    IDLE("IDLE"),
    DEMO("DEMO 5v5"),
    LOOKUP("MATCH LOOKUP")
}

enum class ValoSuggestionKind {
    POSITIVE,
    TIP,
    WARNING
}

data class ValoTrakPlayerStats(
    val riotId: String,
    val currentRank: String = "Unranked",
    val currentRr: Int = 0,
    val peakRank: String = "Unranked",
    val peakSeason: String = "",
    val kd: Float = 0f,
    val winrate: Float = 0f,
    val matchesSampled: Int = 0,
    val acs: Float = 0f,
    val agentRatingScore: Int = 50,
    val agentRatingGrade: String = "B",
    val accountLevel: Int = 0,
    val playingSince: String = "—"
)

data class ValoTrakPlayerEntry(
    val puuid: String,
    val riotId: String,
    val isSelf: Boolean = false,
    val team: String = "Blue",
    val agentName: String = "Unknown",
    val agentRole: String = "",
    val stats: ValoTrakPlayerStats? = null,
    val error: String? = null
)

data class ValoTrakMatchSnapshot(
    val phase: ValoTrakMatchPhase = ValoTrakMatchPhase.IDLE,
    val mapName: String = "—",
    val queueName: String = "Competitive",
    val region: String = "ap",
    val teammates: List<ValoTrakPlayerEntry> = emptyList(),
    val opponents: List<ValoTrakPlayerEntry> = emptyList(),
    val statusMessage: String = "Enter a Riot ID (Name#TAG) and tap Lookup Last Match or Demo 5v5."
)

data class ValoTrakAgentRow(
    val agentName: String,
    val role: String,
    val games: Int,
    val wins: Int,
    val losses: Int,
    val winrate: Float,
    val kd: Float,
    val adr: Float,
    val acs: Float,
    val ddDelta: Float,
    val hsPct: Float,
    val consistencyScore: Int
)

data class ValoTrakSuggestion(
    val category: String,
    val title: String,
    val detail: String,
    val kind: ValoSuggestionKind
)

data class ValoTrakAgentReport(
    val riotId: String = "",
    val region: String = "ap",
    val totalMatches: Int = 0,
    val totalWins: Int = 0,
    val totalLosses: Int = 0,
    val overallWinrate: Float = 0f,
    val overallKd: Float = 0f,
    val overallKad: Float = 0f,
    val overallAdr: Float = 0f,
    val overallAcs: Float = 0f,
    val overallDdDelta: Float = 0f,
    val overallHsPct: Float = 0f,
    val agents: List<ValoTrakAgentRow> = emptyList(),
    val suggestions: List<ValoTrakSuggestion> = emptyList(),
    val aiAnalysis: String = "",
    val aiStatus: String = "",
    val statusMessage: String = "Enter your Riot ID (Name#TAG) and tap Analyze Agents."
)

class ValoTrakService {

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build()

    private data class CachedPlayerRaw(
        val fetchedAtMs: Long,
        val mmrJson: JsonObject?,
        val matchesJson: JsonObject?
    )

    private data class CachedAccount(
        val fetchedAtMs: Long,
        val puuid: String,
        val region: String
    )

    private data class CachedMatchArray(
        val fetchedAtMs: Long,
        val matches: JsonArray
    )

    private val playerCache = ConcurrentHashMap<String, CachedPlayerRaw>()
    private val accountCache = ConcurrentHashMap<String, CachedAccount>()
    private val storedMatchesCache = ConcurrentHashMap<String, CachedMatchArray>()
    private val cacheTtlMs = 10 * 60 * 1000L

    private fun getJson(url: String, apiKey: String): Result<JsonObject> {
        return try {
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", "ValoTrak-Android/1.0")
            if (apiKey.isNotBlank()) {
                reqBuilder.header("Authorization", apiKey.trim())
            }
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val code = resp.code
                val body = resp.body?.string().orEmpty()
                if (code == 429) return Result.failure(Exception("Henrik API rate limit (429). Wait a moment."))
                if (code == 401 || code == 403) return Result.failure(Exception("Henrik API key required/invalid (HTTP $code)."))
                if (!resp.isSuccessful) return Result.failure(Exception("HTTP $code error"))
                val obj = JsonParser.parseString(body).asJsonObject
                Result.success(obj)
            }
        } catch (e: Exception) {
            Result.failure(Exception(e.message ?: "Network error"))
        }
    }

    private fun encode(s: String): String = try {
        URLEncoder.encode(s.trim(), "UTF-8").replace("+", "%20")
    } catch (_: Exception) {
        s.trim()
    }

    private fun parseNameTag(riotId: String): Pair<String, String>? {
        val idx = riotId.lastIndexOf('#')
        if (idx <= 0 || idx >= riotId.length - 1) return null
        val name = riotId.substring(0, idx).trim()
        val tag = riotId.substring(idx + 1).trim()
        if (name.isEmpty() || tag.isEmpty()) return null
        return name to tag
    }

    suspend fun lookupLastMatch(
        riotIdInput: String,
        regionInput: String,
        apiKey: String
    ): ValoTrakMatchSnapshot = withContext(Dispatchers.IO) {
        val pair = parseNameTag(riotIdInput)
            ?: return@withContext ValoTrakMatchSnapshot(
                statusMessage = "Invalid Riot ID. Use Name#TAG format (e.g. Steushio#IND)."
            )
        val region = regionInput.trim().lowercase().ifEmpty { "ap" }
        val (name, tag) = pair

        val accUrl = "https://api.henrikdev.xyz/valorant/v1/account/${encode(name)}/${encode(tag)}"
        val accRes = getJson(accUrl, apiKey)
        if (accRes.isFailure) {
            return@withContext ValoTrakMatchSnapshot(
                region = region,
                statusMessage = accRes.exceptionOrNull()?.message ?: "Account lookup failed"
            )
        }

        val accData = accRes.getOrNull()?.getAsJsonObject("data")
        val targetPuuid = accData?.get("puuid")?.asString.orEmpty()
        val targetRegion = accData?.get("region")?.asString?.lowercase()?.ifBlank { region } ?: region
        if (targetPuuid.isBlank()) {
            return@withContext ValoTrakMatchSnapshot(
                region = targetRegion,
                statusMessage = "Player $name#$tag not found."
            )
        }

        val matchUrl = "https://api.henrikdev.xyz/valorant/v3/by-puuid/matches/$targetRegion/$targetPuuid?size=1"
        val matchRes = getJson(matchUrl, apiKey)
        if (matchRes.isFailure) {
            return@withContext ValoTrakMatchSnapshot(
                region = targetRegion,
                statusMessage = matchRes.exceptionOrNull()?.message ?: "Match lookup failed"
            )
        }

        val matchesArr = matchRes.getOrNull()?.getAsJsonArray("data")
        if (matchesArr == null || matchesArr.size() == 0) {
            return@withContext ValoTrakMatchSnapshot(
                region = targetRegion,
                statusMessage = "No recent matches found for $name#$tag."
            )
        }

        val matchObj = matchesArr[0].asJsonObject
        val meta = matchObj.getAsJsonObject("metadata")
        val mapName = meta?.get("map")?.asString ?: "Unknown"
        val queueName = meta?.get("mode")?.asString ?: "Competitive"
        val allPlayers = matchObj.getAsJsonObject("players")?.getAsJsonArray("all_players") ?: JsonArray()

        var selfTeam = "Blue"
        val rawEntries = mutableListOf<ValoTrakPlayerEntry>()
        for (i in 0 until allPlayers.size()) {
            val p = allPlayers[i].asJsonObject
            val pPuuid = p.get("puuid")?.asString.orEmpty()
            val pName = p.get("name")?.asString.orEmpty()
            val pTag = p.get("tag")?.asString.orEmpty()
            val pTeam = p.get("team")?.asString ?: "Blue"
            val pAgent = p.get("character")?.asString ?: "Unknown"
            val isSelf = pPuuid == targetPuuid
            if (isSelf) selfTeam = pTeam

            val lvl = p.get("level")?.asInt ?: 0
            rawEntries.add(
                ValoTrakPlayerEntry(
                    puuid = pPuuid,
                    riotId = if (pName.isNotBlank()) "$pName#$pTag" else "Player",
                    isSelf = isSelf,
                    team = pTeam,
                    agentName = pAgent,
                    agentRole = agentRoleFor(pAgent),
                    stats = ValoTrakPlayerStats(
                        riotId = "$pName#$pTag",
                        currentRank = p.get("currenttier_patched")?.asString ?: "Unranked",
                        accountLevel = lvl
                    )
                )
            )
        }

        // Enrich all 10 players with MMR & recent K/D/Winrate/ACS in parallel
        val enriched = coroutineScope {
            rawEntries.map { entry ->
                async {
                    if (entry.puuid.isBlank()) entry
                    else enrichPlayerEntry(entry, targetRegion, apiKey)
                }
            }.awaitAll()
        }

        val teammates = enriched.filter { it.team.equals(selfTeam, ignoreCase = true) }
        val opponents = enriched.filter { !it.team.equals(selfTeam, ignoreCase = true) }

        ValoTrakMatchSnapshot(
            phase = ValoTrakMatchPhase.LOOKUP,
            mapName = mapName,
            queueName = queueName,
            region = targetRegion.uppercase(),
            teammates = teammates,
            opponents = opponents,
            statusMessage = "Loaded last $queueName match on $mapName for $name#$tag"
        )
    }

    private fun enrichPlayerEntry(
        entry: ValoTrakPlayerEntry,
        region: String,
        apiKey: String
    ): ValoTrakPlayerEntry {
        val cacheKey = "$region:${entry.puuid}"
        val cached = playerCache[cacheKey]?.takeIf {
            (System.currentTimeMillis() - it.fetchedAtMs) < cacheTtlMs
        }

        val raw = cached ?: run {
            val mmr = getJson("https://api.henrikdev.xyz/valorant/v2/by-puuid/mmr/$region/${entry.puuid}", apiKey).getOrNull()
            val matches = getJson("https://api.henrikdev.xyz/valorant/v3/by-puuid/matches/$region/${entry.puuid}?mode=competitive&size=5", apiKey).getOrNull()
            CachedPlayerRaw(System.currentTimeMillis(), mmr, matches).also {
                playerCache[cacheKey] = it
            }
        }

        val mmrData = raw.mmrJson?.getAsJsonObject("data")
        val curData = mmrData?.getAsJsonObject("current_data")
        val hiData = mmrData?.getAsJsonObject("highest_rank")

        val curRank = curData?.get("currenttierpatched")?.asString ?: entry.stats?.currentRank ?: "Unranked"
        val curRr = curData?.get("ranking_in_tier")?.asInt ?: 0
        val peakRank = hiData?.get("patched_tier")?.asString ?: "Unranked"
        val peakSeason = hiData?.get("season")?.asString?.uppercase().orEmpty()

        var earliestSeason = ""
        val bySeason = mmrData?.getAsJsonObject("by_season")
        if (bySeason != null) {
            earliestSeason = bySeason.keySet().minOrNull()?.uppercase().orEmpty()
        }

        var kills = 0
        var deaths = 0
        var wins = 0
        var totalScore = 0.0
        var totalRounds = 0
        var sampled = 0

        val mArr = raw.matchesJson?.getAsJsonArray("data")
        if (mArr != null) {
            for (i in 0 until mArr.size()) {
                val m = mArr[i].asJsonObject
                val roundsPlayed = m.getAsJsonObject("metadata")?.get("rounds_played")?.asInt ?: 1
                val players = m.getAsJsonObject("players")?.getAsJsonArray("all_players") ?: continue
                var selfObj: JsonObject? = null
                for (j in 0 until players.size()) {
                    val po = players[j].asJsonObject
                    if (po.get("puuid")?.asString == entry.puuid) {
                        selfObj = po
                        break
                    }
                }
                if (selfObj != null) {
                    sampled++
                    val stats = selfObj.getAsJsonObject("stats")
                    kills += stats?.get("kills")?.asInt ?: 0
                    deaths += stats?.get("deaths")?.asInt ?: 0
                    totalScore += stats?.get("score")?.asDouble ?: 0.0
                    totalRounds += roundsPlayed.coerceAtLeast(1)

                    val team = selfObj.get("team")?.asString?.lowercase() ?: "blue"
                    val won = m.getAsJsonObject("teams")?.getAsJsonObject(team)?.get("has_won")?.asBoolean ?: false
                    if (won) wins++
                }
            }
        }

        val kd = if (deaths > 0) kills.toFloat() / deaths else kills.toFloat()
        val wr = if (sampled > 0) (wins.toFloat() / sampled) * 100f else 0f
        val acs = if (totalRounds > 0) (totalScore / totalRounds).toFloat() else 0f
        val rating = computeAgentRating(kd, wr, acs)

        return entry.copy(
            stats = ValoTrakPlayerStats(
                riotId = entry.riotId,
                currentRank = curRank,
                currentRr = curRr,
                peakRank = peakRank,
                peakSeason = peakSeason,
                kd = kd,
                winrate = wr,
                matchesSampled = sampled,
                acs = acs,
                agentRatingScore = rating.first,
                agentRatingGrade = rating.second,
                accountLevel = entry.stats?.accountLevel ?: 0,
                playingSince = if (earliestSeason.isNotEmpty()) earliestSeason else "—"
            )
        )
    }

    suspend fun fetchAgentReport(
        riotIdInput: String,
        regionInput: String,
        modeParam: String?,
        thisActOnly: Boolean,
        apiKey: String,
        knownPuuid: String = ""
    ): ValoTrakAgentReport = withContext(Dispatchers.IO) {
        val pair = parseNameTag(riotIdInput)
            ?: return@withContext ValoTrakAgentReport(
                statusMessage = "Invalid Riot ID. Use Name#TAG format (e.g. Steushio#IND)."
            )
        val region = regionInput.trim().lowercase().ifEmpty { "ap" }
        val (name, tag) = pair
        val accCacheKey = "${name.lowercase()}#${tag.lowercase()}"

        val (puuid, resolvedRegion) = if (knownPuuid.isNotBlank()) {
            knownPuuid.trim() to region
        } else {
            val cachedAcc = accountCache[accCacheKey]?.takeIf {
                (System.currentTimeMillis() - it.fetchedAtMs) < cacheTtlMs
            }
            if (cachedAcc != null) {
                cachedAcc.puuid to cachedAcc.region
            } else {
                val accRes = getJson("https://api.henrikdev.xyz/valorant/v1/account/${encode(name)}/${encode(tag)}", apiKey)
                if (accRes.isFailure) {
                    return@withContext ValoTrakAgentReport(
                        riotId = "$name#$tag",
                        region = region,
                        statusMessage = accRes.exceptionOrNull()?.message ?: "Account lookup failed"
                    )
                }
                val accData = accRes.getOrNull()?.getAsJsonObject("data")
                val resolvedPuuid = accData?.get("puuid")?.asString.orEmpty()
                val resReg = accData?.get("region")?.asString?.lowercase()?.ifBlank { region } ?: region
                if (resolvedPuuid.isBlank()) {
                    return@withContext ValoTrakAgentReport(
                        riotId = "$name#$tag",
                        region = resReg,
                        statusMessage = "Player $name#$tag not found."
                    )
                }
                accountCache[accCacheKey] = CachedAccount(System.currentTimeMillis(), resolvedPuuid, resReg)
                resolvedPuuid to resReg
            }
        }

        val modeKey = modeParam?.ifBlank { null } ?: "all"
        val storedCacheKey = "stored:$resolvedRegion:$puuid:$modeKey"
        val cachedArr = storedMatchesCache[storedCacheKey]?.takeIf {
            (System.currentTimeMillis() - it.fetchedAtMs) < cacheTtlMs
        }?.matches

        val mArr: JsonArray = if (cachedArr != null) {
            cachedArr
        } else {
            val modeQuery = if (!modeParam.isNullOrBlank()) "?mode=$modeParam" else ""
            val storedUrl = "https://api.henrikdev.xyz/valorant/v1/by-puuid/stored-matches/$resolvedRegion/$puuid$modeQuery"
            val storedRes = getJson(storedUrl, apiKey)
            var arr = storedRes.getOrNull()?.getAsJsonArray("data")

            if (storedRes.isFailure && arr == null) {
                val errMsg = storedRes.exceptionOrNull()?.message.orEmpty()
                if (errMsg.contains("429") || errMsg.contains("API key", ignoreCase = true)) {
                    return@withContext ValoTrakAgentReport(
                        riotId = "$name#$tag",
                        region = resolvedRegion,
                        statusMessage = errMsg
                    )
                }
            }

            if (arr == null || arr.size() == 0) {
                val v3Mode = if (!modeParam.isNullOrBlank()) "&mode=$modeParam" else ""
                val v3Url = "https://api.henrikdev.xyz/valorant/v3/by-puuid/matches/$resolvedRegion/$puuid?size=20$v3Mode"
                val v3Res = getJson(v3Url, apiKey)
                if (v3Res.isFailure && (arr == null || arr.size() == 0)) {
                    return@withContext ValoTrakAgentReport(
                        riotId = "$name#$tag",
                        region = resolvedRegion,
                        statusMessage = v3Res.exceptionOrNull()?.message ?: "Matches fetch failed"
                    )
                }
                arr = v3Res.getOrNull()?.getAsJsonArray("data")
            }

            if (arr == null || arr.size() == 0) {
                return@withContext ValoTrakAgentReport(
                    riotId = "$name#$tag",
                    region = resolvedRegion,
                    statusMessage = "No matches found for $name#$tag."
                )
            }
            storedMatchesCache[storedCacheKey] = CachedMatchArray(System.currentTimeMillis(), arr)
            arr
        }

        // Determine latest Act from stored-matches meta.season.short or v3 metadata.season_id
        var latestSeasonShort = ""
        var latestSort = -1
        for (i in 0 until mArr.size()) {
            val m = mArr[i].asJsonObject
            val short = m.getAsJsonObject("meta")
                ?.getAsJsonObject("season")
                ?.get("short")?.asString
            if (!short.isNullOrBlank()) {
                val sk = seasonSortKey(short)
                if (sk != 9999 && sk > latestSort) {
                    latestSort = sk
                    latestSeasonShort = short
                }
            }
        }
        val activeV3Season = if (thisActOnly && latestSeasonShort.isBlank()) {
            mArr[0].asJsonObject.getAsJsonObject("metadata")?.get("season_id")?.asString
        } else null

        data class Acc(
            var games: Int = 0,
            var wins: Int = 0,
            var kills: Int = 0,
            var deaths: Int = 0,
            var assists: Int = 0,
            var score: Double = 0.0,
            var dmgMade: Double = 0.0,
            var dmgTaken: Double = 0.0,
            var rounds: Int = 0,
            var headshots: Int = 0,
            var bodyshots: Int = 0,
            var legshots: Int = 0,
            val matchKds: MutableList<Float> = mutableListOf()
        )

        val byAgent = mutableMapOf<String, Acc>()
        val byMap = mutableMapOf<String, Pair<Int, Int>>() // games to wins
        val total = Acc()

        for (i in 0 until mArr.size()) {
            val m = mArr[i].asJsonObject
            val storedMeta = m.getAsJsonObject("meta")
            val storedStats = m.getAsJsonObject("stats")

            if (storedMeta != null && storedStats != null) {
                // stored-matches v1 format
                val seasonShort = storedMeta.getAsJsonObject("season")?.get("short")?.asString.orEmpty()
                if (thisActOnly && latestSeasonShort.isNotBlank() && !seasonShort.equals(latestSeasonShort, ignoreCase = true)) {
                    continue
                }

                val mapEl = storedMeta.get("map")
                val mapName = when {
                    mapEl == null || mapEl.isJsonNull -> "Unknown"
                    mapEl.isJsonObject -> mapEl.asJsonObject.get("name")?.asString ?: "Unknown"
                    else -> mapEl.asString
                }

                val teamKey = storedStats.get("team")?.asString?.lowercase() ?: "blue"
                val otherKey = if (teamKey == "red") "blue" else "red"
                val teamsObj = m.getAsJsonObject("teams")
                val myEl = teamsObj?.get(teamKey)
                val oppEl = teamsObj?.get(otherKey)

                val (roundsPlayed, won) = if (myEl != null && myEl.isJsonPrimitive && oppEl != null && oppEl.isJsonPrimitive) {
                    val mySc = myEl.asInt
                    val oppSc = oppEl.asInt
                    (mySc + oppSc).coerceAtLeast(1) to (mySc > oppSc)
                } else {
                    val myObj = if (myEl != null && myEl.isJsonObject) myEl.asJsonObject else null
                    val rw = myObj?.get("rounds_won")?.asInt ?: 0
                    val rl = myObj?.get("rounds_lost")?.asInt ?: 0
                    val w = myObj?.get("won")?.asBoolean ?: myObj?.get("has_won")?.asBoolean ?: (rw > rl)
                    (rw + rl).coerceAtLeast(1) to w
                }

                val charEl = storedStats.get("character")
                val agent = when {
                    charEl == null || charEl.isJsonNull -> "Unknown"
                    charEl.isJsonObject -> charEl.asJsonObject.get("name")?.asString ?: "Unknown"
                    else -> charEl.asString
                }

                val k = storedStats.get("kills")?.asInt ?: 0
                val d = storedStats.get("deaths")?.asInt ?: 0
                val a = storedStats.get("assists")?.asInt ?: 0
                val s = storedStats.get("score")?.asDouble ?: 0.0
                val shotsObj = storedStats.getAsJsonObject("shots")
                val hs = storedStats.get("headshots")?.asInt ?: shotsObj?.get("head")?.asInt ?: 0
                val bs = storedStats.get("bodyshots")?.asInt ?: shotsObj?.get("body")?.asInt ?: 0
                val ls = storedStats.get("legshots")?.asInt ?: shotsObj?.get("leg")?.asInt ?: 0
                val dmgObj = storedStats.getAsJsonObject("damage")
                val dm = dmgObj?.get("made")?.asDouble ?: 0.0
                val dt = dmgObj?.get("received")?.asDouble ?: 0.0
                val mkd = if (d > 0) k.toFloat() / d else k.toFloat()

                listOf(total, byAgent.getOrPut(agent) { Acc() }).forEach { acc ->
                    acc.games++
                    if (won) acc.wins++
                    acc.kills += k
                    acc.deaths += d
                    acc.assists += a
                    acc.score += s
                    acc.dmgMade += dm
                    acc.dmgTaken += dt
                    acc.rounds += roundsPlayed
                    acc.headshots += hs
                    acc.bodyshots += bs
                    acc.legshots += ls
                    acc.matchKds.add(mkd)
                }
                val prevMap = byMap[mapName] ?: (0 to 0)
                byMap[mapName] = (prevMap.first + 1) to (prevMap.second + if (won) 1 else 0)
            } else {
                // v3/matches fallback format
                val meta = m.getAsJsonObject("metadata") ?: continue
                if (activeV3Season != null && meta.get("season_id")?.asString != activeV3Season) continue

                val mapName = meta.get("map")?.asString ?: "Unknown"
                val roundsPlayed = (meta.get("rounds_played")?.asInt ?: 1).coerceAtLeast(1)
                val players = m.getAsJsonObject("players")?.getAsJsonArray("all_players") ?: continue
                var selfObj: JsonObject? = null
                for (j in 0 until players.size()) {
                    val po = players[j].asJsonObject
                    if (po.get("puuid")?.asString == puuid) {
                        selfObj = po
                        break
                    }
                }
                if (selfObj == null) continue

                val agent = selfObj.get("character")?.asString ?: "Unknown"
                val stats = selfObj.getAsJsonObject("stats") ?: continue
                val k = stats.get("kills")?.asInt ?: 0
                val d = stats.get("deaths")?.asInt ?: 0
                val a = stats.get("assists")?.asInt ?: 0
                val s = stats.get("score")?.asDouble ?: 0.0
                val hs = stats.get("headshots")?.asInt ?: 0
                val bs = stats.get("bodyshots")?.asInt ?: 0
                val ls = stats.get("legshots")?.asInt ?: 0
                val dm = selfObj.get("damage_made")?.asDouble ?: 0.0
                val dt = selfObj.get("damage_received")?.asDouble ?: 0.0
                val mkd = if (d > 0) k.toFloat() / d else k.toFloat()

                val team = selfObj.get("team")?.asString?.lowercase() ?: "blue"
                val won = m.getAsJsonObject("teams")?.getAsJsonObject(team)?.get("has_won")?.asBoolean ?: false

                listOf(total, byAgent.getOrPut(agent) { Acc() }).forEach { acc ->
                    acc.games++
                    if (won) acc.wins++
                    acc.kills += k
                    acc.deaths += d
                    acc.assists += a
                    acc.score += s
                    acc.dmgMade += dm
                    acc.dmgTaken += dt
                    acc.rounds += roundsPlayed
                    acc.headshots += hs
                    acc.bodyshots += bs
                    acc.legshots += ls
                    acc.matchKds.add(mkd)
                }
                val prevMap = byMap[mapName] ?: (0 to 0)
                byMap[mapName] = (prevMap.first + 1) to (prevMap.second + if (won) 1 else 0)
            }
        }

        if (total.games == 0) {
            return@withContext ValoTrakAgentReport(
                riotId = "$name#$tag",
                region = resolvedRegion,
                statusMessage = "No matching games in selected filter."
            )
        }

        val agentRows = byAgent.entries.map { (agent, a) ->
            val wr = (a.wins.toFloat() / a.games) * 100f
            val kd = if (a.deaths > 0) a.kills.toFloat() / a.deaths else a.kills.toFloat()
            val adr = (a.dmgMade / a.rounds.coerceAtLeast(1)).toFloat()
            val acs = (a.score / a.rounds.coerceAtLeast(1)).toFloat()
            val dd = ((a.dmgMade - a.dmgTaken) / a.rounds.coerceAtLeast(1)).toFloat()
            val shots = (a.headshots + a.bodyshots + a.legshots).coerceAtLeast(1)
            val hsPct = (a.headshots.toFloat() / shots) * 100f
            val consistency = computeConsistencyScore(a.games, a.wins, kd, a.matchKds)
            ValoTrakAgentRow(
                agentName = agent,
                role = agentRoleFor(agent),
                games = a.games,
                wins = a.wins,
                losses = a.games - a.wins,
                winrate = wr,
                kd = kd,
                adr = adr,
                acs = acs,
                ddDelta = dd,
                hsPct = hsPct,
                consistencyScore = consistency
            )
        }.sortedWith(compareByDescending<ValoTrakAgentRow> { it.games }.thenByDescending { it.consistencyScore })

        val overallWr = (total.wins.toFloat() / total.games) * 100f
        val overallKd = if (total.deaths > 0) total.kills.toFloat() / total.deaths else total.kills.toFloat()
        val overallKad = if (total.deaths > 0) (total.kills + total.assists).toFloat() / total.deaths else (total.kills + total.assists).toFloat()
        val overallAdr = (total.dmgMade / total.rounds.coerceAtLeast(1)).toFloat()
        val overallAcs = (total.score / total.rounds.coerceAtLeast(1)).toFloat()
        val overallDd = ((total.dmgMade - total.dmgTaken) / total.rounds.coerceAtLeast(1)).toFloat()
        val totalShots = (total.headshots + total.bodyshots + total.legshots).coerceAtLeast(1)
        val overallHs = (total.headshots.toFloat() / totalShots) * 100f

        val suggestions = buildSuggestions(total.games, overallWr, overallKd, overallAdr, overallDd, overallHs, agentRows, byMap)

        ValoTrakAgentReport(
            riotId = "$name#$tag",
            region = resolvedRegion.uppercase(),
            totalMatches = total.games,
            totalWins = total.wins,
            totalLosses = total.games - total.wins,
            overallWinrate = overallWr,
            overallKd = overallKd,
            overallKad = overallKad,
            overallAdr = overallAdr,
            overallAcs = overallAcs,
            overallDdDelta = overallDd,
            overallHsPct = overallHs,
            agents = agentRows,
            suggestions = suggestions,
            statusMessage = "Analyzed ${total.games} matches for $name#$tag" +
                if (thisActOnly && latestSeasonShort.isNotBlank()) " (${latestSeasonShort.uppercase()})" else ""
        )
    }

    suspend fun analyzeReportWithNvidiaAi(
        report: ValoTrakAgentReport,
        nvidiaApiKey: String,
        nvidiaModel: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val apiKey = nvidiaApiKey.trim()
        if (apiKey.isBlank()) {
            return@withContext Result.failure(Exception("No NVIDIA API key configured. Set it in the AI Bot tab."))
        }
        val model = nvidiaModel.ifBlank { "nvidia/nemotron-3.5-lightning-30b-a3b" }

        val totalGames = report.totalMatches.coerceAtLeast(1)
        val agentsSummary = report.agents.take(8).joinToString("\n") { a ->
            val sharePct = ((a.games.toFloat() / totalGames) * 100f).roundToInt()
            val bayesianWr = (((a.wins + 4f) / (a.games + 8f)) * 100f).roundToInt()
            "- ${a.agentName} (${a.role.ifBlank { "Flex" }}): ${a.games}G ($sharePct% of matches), ${a.wins}W-${a.losses}L " +
                "(Raw ${a.winrate.roundToInt()}% WR, Sample-Adjusted ${bayesianWr}% WR), " +
                "K/D ${String.format("%.2f", a.kd)}, ACS ${a.acs.roundToInt()}, ADR ${a.adr.roundToInt()}, " +
                "DDΔ ${a.ddDelta.roundToInt()}, HS ${a.hsPct.roundToInt()}%, Consistency ${a.consistencyScore}/100"
        }

        val prompt = """
            Analyze this Valorant player's full dataset and compare every agent against the others before giving advice:
            Player: ${report.riotId} (${report.region})
            Total Sample: ${report.totalMatches} matches (${report.totalWins}W-${report.totalLosses}L, ${report.overallWinrate.roundToInt()}% WR)
            Overall: K/D ${String.format("%.2f", report.overallKd)}, KAD ${String.format("%.2f", report.overallKad)}, ACS ${report.overallAcs.roundToInt()}, ADR ${report.overallAdr.roundToInt()}, DDΔ ${report.overallDdDelta.roundToInt()}, HS ${report.overallHsPct.roundToInt()}%

            All Agents Played (sorted by matches played):
            $agentsSummary

            CRITICAL EVALUATION RULES:
            - Compare agents against each other using matches played (% share), wins, K/D, DDΔ, ACS, and Consistency score.
            - Account for sample size! For example, 90 games at 50% WR is much more proven than 13 games at 70% WR or 2 games at 100% WR. Explicitly mention when an agent has too few games to trust its raw winrate, and weigh high-volume proven agents vs promising smaller-sample picks accurately.

            Provide a crisp 3-section coaching response (under 200 words total, bullet points, no fluff):
            1. Agent Comparison & Consistency (compare top-played agents vs smaller-sample agents using matches, WR, K/D, consistency)
            2. Mechanics & Impact (aim/HS%, damage delta, duel discipline)
            3. Next 3 Games Action Plan (specific agent & habit recommendations)
        """.trimIndent()

        try {
            val messages = JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "system")
                    addProperty("content", "You are an expert Immortal/Radiant Valorant coach. Be direct, data-driven, and concise.")
                })
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", prompt)
                })
            }
            val payload = JsonObject().apply {
                addProperty("model", model)
                add("messages", messages)
                addProperty("max_tokens", 420)
                addProperty("temperature", 0.4)
                add("chat_template_kwargs", JsonObject().apply {
                    addProperty("enable_thinking", false)
                })
            }

            val req = Request.Builder()
                .url("https://integrate.api.nvidia.com/v1/chat/completions")
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(Exception("NVIDIA AI HTTP ${resp.code}"))
                }
                val root = JsonParser.parseString(body).asJsonObject
                val msg = root.getAsJsonArray("choices")
                    ?.firstOrNull()?.asJsonObject
                    ?.getAsJsonObject("message")
                val contentElem = msg?.get("content")
                val reasoningElem = msg?.get("reasoning_content")
                var content = when {
                    contentElem != null && !contentElem.isJsonNull -> contentElem.asString.trim()
                    reasoningElem != null && !reasoningElem.isJsonNull -> reasoningElem.asString.trim()
                    else -> ""
                }
                content = content.replace(Regex("<think>[\\s\\S]*?</think>"), "").trim()
                if (content.isBlank()) {
                    Result.failure(Exception("NVIDIA AI returned an empty response."))
                } else {
                    Result.success(content)
                }
            }
        } catch (e: Exception) {
            Result.failure(Exception(e.message ?: "NVIDIA AI request failed"))
        }
    }

    private fun seasonSortKey(short: String): Int {
        val s = short.trim().lowercase()
        val eIdx = s.indexOf('e')
        val aIdx = s.indexOf('a')
        if (eIdx == 0 && aIdx > 1) {
            val ep = s.substring(1, aIdx).toIntOrNull() ?: return 9999
            val act = s.substring(aIdx + 1).toIntOrNull() ?: return 9999
            return ep * 10 + act
        }
        val vIdx = s.indexOf('v')
        if (vIdx == 0 && aIdx > 1) {
            val yr = s.substring(1, aIdx).toIntOrNull() ?: return 9999
            val act = s.substring(aIdx + 1).toIntOrNull() ?: return 9999
            return yr * 100 + act
        }
        return 9999
    }

    private fun computeConsistencyScore(games: Int, wins: Int, kd: Float, matchKds: List<Float>): Int {
        if (games == 0) return 0
        // Shrink winrate toward 50% for small sample sizes so 2W-0L does not outrank 50+ game mains
        val smoothedWr = ((wins + 4f) / (games + 8f)) * 100f
        val confidence = games.toFloat() / (games + 8f)
        val mean = matchKds.sum() / matchKds.size.coerceAtLeast(1)
        val variance = if (matchKds.size > 1) {
            matchKds.sumOf { ((it - mean).toDouble()).pow(2) }.toFloat() / matchKds.size
        } else {
            0.25f
        }
        val stdDev = sqrt(variance)
        val sampleBonus = confidence * 18f
        val stabilityScale = games.coerceAtMost(5).toFloat() / 5f
        val stabilityBonus = ((16f - stdDev * 14f).coerceIn(0f, 16f)) * stabilityScale
        val raw = (smoothedWr * 0.42f) + (kd.coerceIn(0f, 2.0f) * 20f) + sampleBonus + stabilityBonus
        return raw.coerceIn(10f, 99f).roundToInt()
    }

    private fun buildSuggestions(
        totalGames: Int,
        wr: Float,
        kd: Float,
        adr: Float,
        dd: Float,
        hsPct: Float,
        agents: List<ValoTrakAgentRow>,
        byMap: Map<String, Pair<Int, Int>>
    ): List<ValoTrakSuggestion> {
        val list = mutableListOf<ValoTrakSuggestion>()

        val minProvenGames = (totalGames * 0.10f).roundToInt().coerceIn(5, 15)
        val consistent = agents.filter { it.games >= minProvenGames }.maxByOrNull { it.consistencyScore }
            ?: agents.filter { it.games >= 3 }.maxByOrNull { it.consistencyScore }
            ?: agents.firstOrNull()
        if (consistent != null) {
            list.add(
                ValoTrakSuggestion(
                    "Most Consistent Agent",
                    "${consistent.agentName} (${consistent.role.ifBlank { "Flex" }}) — Consistency ${consistent.consistencyScore}/100",
                    "${consistent.wins}W-${consistent.losses}L (${consistent.winrate.roundToInt()}% WR), ${String.format("%.2f", consistent.kd)} K/D, ${consistent.acs.roundToInt()} ACS across ${consistent.games} games.",
                    if (consistent.consistencyScore >= 65) ValoSuggestionKind.POSITIVE else ValoSuggestionKind.TIP
                )
            )
        }

        val bestMap = byMap.entries.filter { it.value.first >= 2 }
            .maxByOrNull { it.value.second.toFloat() / it.value.first }
        if (bestMap != null) {
            val mapWr = (bestMap.value.second.toFloat() / bestMap.value.first) * 100f
            list.add(
                ValoTrakSuggestion(
                    "Strongest Map",
                    "${bestMap.key} (${mapWr.roundToInt()}% WR)",
                    "${bestMap.value.second}W-${bestMap.value.first - bestMap.value.second}L across ${bestMap.value.first} games.",
                    if (mapWr >= 55f) ValoSuggestionKind.POSITIVE else ValoSuggestionKind.TIP
                )
            )
        }
        if (hsPct < 15f) {
            list.add(
                ValoTrakSuggestion(
                    "Aim",
                    "Crosshair Placement (${hsPct.roundToInt()}% HS)",
                    "Headshot % is below 15%. Focus on pre-aiming head height on common angles.",
                    ValoSuggestionKind.WARNING
                )
            )
        } else if (hsPct >= 23f) {
            list.add(
                ValoTrakSuggestion(
                    "Aim",
                    "Sharp Headshots (${hsPct.roundToInt()}% HS)",
                    "Strong precision! Keep taking disciplined first-contact duels.",
                    ValoSuggestionKind.POSITIVE
                )
            )
        }

        if (dd < 0f) {
            list.add(
                ValoTrakSuggestion(
                    "Survival",
                    "Negative Damage Delta (${dd.roundToInt()} DDΔ)",
                    "Taking more damage than dealt per round. Play around cover and trade with teammates.",
                    ValoSuggestionKind.WARNING
                )
            )
        } else if (dd >= 15f) {
            list.add(
                ValoTrakSuggestion(
                    "Impact",
                    "High Round Impact (+${dd.roundToInt()} DDΔ)",
                    "Consistently out-damaging opponents every round (${adr.roundToInt()} ADR).",
                    ValoSuggestionKind.POSITIVE
                )
            )
        }

        if (kd < 0.95f) {
            list.add(
                ValoTrakSuggestion(
                    "Duels",
                    "Play With Teammates (${String.format("%.2f", kd)} K/D)",
                    "Avoid isolated 1v1 dry peeks; ask for flashes or double-swing.",
                    ValoSuggestionKind.TIP
                )
            )
        }

        val bestAgent = (agents.filter { it.games >= minProvenGames }.ifEmpty { agents.filter { it.games >= 3 } }.ifEmpty { agents })
            .maxByOrNull { (it.wins + 4f) / (it.games + 8f) }
        if (bestAgent != null) {
            list.add(
                ValoTrakSuggestion(
                    "Agent Pool",
                    "Best Proven Pick: ${bestAgent.agentName} (${bestAgent.winrate.roundToInt()}% WR)",
                    "${bestAgent.wins}W-${bestAgent.losses}L with ${String.format("%.2f", bestAgent.kd)} K/D and ${bestAgent.consistencyScore}/100 consistency across ${bestAgent.games} games.",
                    if (bestAgent.winrate >= 50f) ValoSuggestionKind.POSITIVE else ValoSuggestionKind.TIP
                )
            )
        }

        if (list.isEmpty()) {
            list.add(
                ValoTrakSuggestion(
                    "Form",
                    "Steady Performance (${wr.roundToInt()}% WR)",
                    "Balanced stats across recent matches. Keep grinding!",
                    ValoSuggestionKind.POSITIVE
                )
            )
        }
        return list
    }

    fun buildDemoSnapshot(): ValoTrakMatchSnapshot {
        val allies = listOf(
            ValoTrakPlayerEntry("demo1", "Steushio#IND", true, "Blue", "Yoru", "Duelist",
                ValoTrakPlayerStats("Steushio#IND", "Diamond 1", 62, "Ascendant 1", "E8A2", 1.24f, 58f, 10, 241f, 86, "S", 214, "E5A1")),
            ValoTrakPlayerEntry("demo2", "Aarav#777", false, "Blue", "Omen", "Controller",
                ValoTrakPlayerStats("Aarav#777", "Platinum 3", 84, "Diamond 2", "E8A1", 1.08f, 53f, 10, 205f, 74, "A", 168, "E6A1")),
            ValoTrakPlayerEntry("demo3", "Kira#MUM", false, "Blue", "Sova", "Initiator",
                ValoTrakPlayerStats("Kira#MUM", "Diamond 1", 19, "Diamond 3", "E7A3", 1.02f, 51f, 10, 194f, 70, "B+", 145, "E6A2")),
            ValoTrakPlayerEntry("demo4", "Zexy#001", false, "Blue", "Cypher", "Sentinel",
                ValoTrakPlayerStats("Zexy#001", "Platinum 2", 44, "Diamond 1", "E8A1", 0.96f, 49f, 10, 182f, 65, "B", 112, "E7A1")),
            ValoTrakPlayerEntry("demo5", "Rohan#VAL", false, "Blue", "Jett", "Duelist",
                ValoTrakPlayerStats("Rohan#VAL", "Diamond 2", 41, "Ascendant 1", "E8A3", 1.31f, 61f, 10, 258f, 91, "S+", 230, "E4A2"))
        )
        val enemies = listOf(
            ValoTrakPlayerEntry("demo6", "ViperMain#AP", false, "Red", "Clove", "Controller",
                ValoTrakPlayerStats("ViperMain#AP", "Diamond 1", 55, "Diamond 2", "E8A2", 1.11f, 54f, 10, 212f, 77, "A", 190, "E5A3")),
            ValoTrakPlayerEntry("demo7", "ShroudJr#99", false, "Red", "Reyna", "Duelist",
                ValoTrakPlayerStats("ShroudJr#99", "Diamond 2", 77, "Ascendant 2", "E7A2", 1.29f, 57f, 10, 249f, 88, "S", 256, "E3A1")),
            ValoTrakPlayerEntry("demo8", "Nox#1337", false, "Red", "Killjoy", "Sentinel",
                ValoTrakPlayerStats("Nox#1337", "Platinum 3", 31, "Diamond 1", "E8A1", 0.94f, 47f, 10, 176f, 61, "B-", 98, "E7A2")),
            ValoTrakPlayerEntry("demo9", "Flick#IND", false, "Red", "Skye", "Initiator",
                ValoTrakPlayerStats("Flick#IND", "Diamond 1", 12, "Diamond 1", "E9A1", 1.05f, 52f, 10, 198f, 71, "B+", 134, "E6A3")),
            ValoTrakPlayerEntry("demo10", "Ghost#404", false, "Red", "Raze", "Duelist",
                ValoTrakPlayerStats("Ghost#404", "Platinum 3", 90, "Diamond 3", "E8A1", 1.15f, 55f, 10, 224f, 80, "A+", 175, "E5A2"))
        )
        return ValoTrakMatchSnapshot(
            phase = ValoTrakMatchPhase.DEMO,
            mapName = "Ascent",
            queueName = "Competitive",
            region = "AP",
            teammates = allies,
            opponents = enemies,
            statusMessage = "Demo 5v5 Lobby loaded (Ascent • Competitive)"
        )
    }

    private fun computeAgentRating(kd: Float, wr: Float, acs: Float): Pair<Int, String> {
        val kdNorm = ((kd / 1.5f) * 40f).coerceIn(0f, 45f)
        val wrNorm = ((wr / 100f) * 30f).coerceIn(0f, 30f)
        val acsNorm = ((acs / 280f) * 30f).coerceIn(0f, 30f)
        val score = (kdNorm + wrNorm + acsNorm).roundToInt().coerceIn(0, 100)
        val grade = when {
            score >= 90 -> "S+"
            score >= 82 -> "S"
            score >= 76 -> "A+"
            score >= 70 -> "A"
            score >= 63 -> "B+"
            score >= 55 -> "B"
            score >= 45 -> "C"
            else -> "D"
        }
        return score to grade
    }

    private fun agentRoleFor(agent: String): String = when (agent.lowercase()) {
        "jett", "reyna", "raze", "phoenix", "yoru", "neon", "iso", "waylay" -> "Duelist"
        "sova", "breach", "skye", "kayo", "kay/o", "fade", "gekko", "tejo" -> "Initiator"
        "brimstone", "omen", "viper", "astra", "harbor", "clove" -> "Controller"
        "sage", "cypher", "killjoy", "chamber", "deadlock", "vyse" -> "Sentinel"
        else -> ""
    }
}
