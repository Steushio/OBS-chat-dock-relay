package com.obs.chat.relay.valorant

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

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
    val statusMessage: String = "Enter your Riot ID (Name#TAG) and tap Analyze Agents."
)

class ValoTrakService {

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private data class CachedPlayerRaw(
        val fetchedAtMs: Long,
        val mmrJson: JsonObject?,
        val matchesJson: JsonObject?
    )

    private val playerCache = ConcurrentHashMap<String, CachedPlayerRaw>()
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
        apiKey: String
    ): ValoTrakAgentReport = withContext(Dispatchers.IO) {
        val pair = parseNameTag(riotIdInput)
            ?: return@withContext ValoTrakAgentReport(
                statusMessage = "Invalid Riot ID. Use Name#TAG format (e.g. Steushio#IND)."
            )
        val region = regionInput.trim().lowercase().ifEmpty { "ap" }
        val (name, tag) = pair

        val accRes = getJson("https://api.henrikdev.xyz/valorant/v1/account/${encode(name)}/${encode(tag)}", apiKey)
        if (accRes.isFailure) {
            return@withContext ValoTrakAgentReport(
                riotId = "$name#$tag",
                region = region,
                statusMessage = accRes.exceptionOrNull()?.message ?: "Account lookup failed"
            )
        }
        val accData = accRes.getOrNull()?.getAsJsonObject("data")
        val puuid = accData?.get("puuid")?.asString.orEmpty()
        val resolvedRegion = accData?.get("region")?.asString?.lowercase()?.ifBlank { region } ?: region
        if (puuid.isBlank()) {
            return@withContext ValoTrakAgentReport(
                riotId = "$name#$tag",
                region = resolvedRegion,
                statusMessage = "Player $name#$tag not found."
            )
        }

        val modeQuery = if (!modeParam.isNullOrBlank()) "&mode=$modeParam" else ""
        val matchesUrl = "https://api.henrikdev.xyz/valorant/v3/by-puuid/matches/$resolvedRegion/$puuid?size=15$modeQuery"
        val matchesRes = getJson(matchesUrl, apiKey)
        if (matchesRes.isFailure) {
            return@withContext ValoTrakAgentReport(
                riotId = "$name#$tag",
                region = resolvedRegion,
                statusMessage = matchesRes.exceptionOrNull()?.message ?: "Matches fetch failed"
            )
        }

        val mArr = matchesRes.getOrNull()?.getAsJsonArray("data")
        if (mArr == null || mArr.size() == 0) {
            return@withContext ValoTrakAgentReport(
                riotId = "$name#$tag",
                region = resolvedRegion,
                statusMessage = "No matches found for $name#$tag."
            )
        }

        val activeSeason = if (thisActOnly) {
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
            var legshots: Int = 0
        )

        val byAgent = mutableMapOf<String, Acc>()
        val total = Acc()

        for (i in 0 until mArr.size()) {
            val m = mArr[i].asJsonObject
            val meta = m.getAsJsonObject("metadata") ?: continue
            if (activeSeason != null && meta.get("season_id")?.asString != activeSeason) continue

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
            val score = computeAgentRating(kd, wr, acs).first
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
                consistencyScore = score
            )
        }.sortedByDescending { it.games }

        val overallWr = (total.wins.toFloat() / total.games) * 100f
        val overallKd = if (total.deaths > 0) total.kills.toFloat() / total.deaths else total.kills.toFloat()
        val overallKad = if (total.deaths > 0) (total.kills + total.assists).toFloat() / total.deaths else (total.kills + total.assists).toFloat()
        val overallAdr = (total.dmgMade / total.rounds.coerceAtLeast(1)).toFloat()
        val overallAcs = (total.score / total.rounds.coerceAtLeast(1)).toFloat()
        val overallDd = ((total.dmgMade - total.dmgTaken) / total.rounds.coerceAtLeast(1)).toFloat()
        val totalShots = (total.headshots + total.bodyshots + total.legshots).coerceAtLeast(1)
        val overallHs = (total.headshots.toFloat() / totalShots) * 100f

        val suggestions = buildSuggestions(overallWr, overallKd, overallAdr, overallDd, overallHs, agentRows)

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
            statusMessage = "Analyzed ${total.games} matches for $name#$tag"
        )
    }

    private fun buildSuggestions(
        wr: Float,
        kd: Float,
        adr: Float,
        dd: Float,
        hsPct: Float,
        agents: List<ValoTrakAgentRow>
    ): List<ValoTrakSuggestion> {
        val list = mutableListOf<ValoTrakSuggestion>()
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

        val bestAgent = agents.filter { it.games >= 2 }.maxByOrNull { it.winrate }
        if (bestAgent != null) {
            list.add(
                ValoTrakSuggestion(
                    "Agent Pool",
                    "Best Pick: ${bestAgent.agentName} (${bestAgent.winrate.roundToInt()}% WR)",
                    "${bestAgent.wins}W-${bestAgent.losses}L with ${String.format("%.2f", bestAgent.kd)} K/D across ${bestAgent.games} games.",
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
