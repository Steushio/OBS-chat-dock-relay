package com.obs.chat.relay.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.obs.chat.relay.OBSChatRelayApp
import com.obs.chat.relay.ui.components.PrivacyEyeIconButton
import com.obs.chat.relay.ui.components.privacyVisualTransformation
import com.obs.chat.relay.ui.theme.*
import com.obs.chat.relay.valorant.*
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun ValoTrakScreen() {
    val scope = rememberCoroutineScope()
    val controller = remember { OBSChatRelayApp.instance.controller }
    val prefs = controller.prefs
    val valoTrak = remember { ValoTrakService() }

    val defaultRiotId = remember {
        val n = prefs.valorantName.trim().ifEmpty { "Steushio" }
        val t = prefs.valorantTag.trim().ifEmpty { "IND" }
        "$n#$t"
    }

    var riotIdInput by remember { mutableStateOf(defaultRiotId) }
    var regionInput by remember { mutableStateOf(prefs.valorantRegion.ifBlank { "ap" }) }
    var apiKeyInput by remember { mutableStateOf(prefs.henrikApiKey) }

    var activeSubTab by remember { mutableIntStateOf(0) } // 0 = 5v5 Match Lookup, 1 = Agent Analyzer
    var isLoading by remember { mutableStateOf(false) }

    var snapshot by remember { mutableStateOf(ValoTrakMatchSnapshot()) }
    var agentReport by remember { mutableStateOf(ValoTrakAgentReport()) }

    var selectedMode by remember { mutableStateOf("competitive") } // "competitive", "unrated", "swiftplay", ""
    var thisActOnly by remember { mutableStateOf(true) }

    fun syncPrefsFromInput() {
        val idx = riotIdInput.lastIndexOf('#')
        if (idx > 0 && idx < riotIdInput.length - 1) {
            prefs.valorantName = riotIdInput.substring(0, idx).trim()
            prefs.valorantTag = riotIdInput.substring(idx + 1).trim()
        }
        prefs.valorantRegion = regionInput.trim().lowercase().ifEmpty { "ap" }
        prefs.henrikApiKey = apiKeyInput.trim()
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Header
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("🎯 ValoTrak", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = TextMain)
                    Text("5v5 Match Tracker, Rank & Agent Analyzer", fontSize = 12.sp, color = TextMuted)
                }
                Surface(
                    color = AccentRed.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(8.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, AccentRed)
                ) {
                    Text(
                        text = if (activeSubTab == 0) snapshot.phase.label else "AGENTS",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = AccentRed,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
        }

        // 2. Player Lookup & API Config Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = CardDark),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, BorderDark, RoundedCornerShape(16.dp))
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = riotIdInput,
                            onValueChange = { riotIdInput = it },
                            label = { Text("Riot ID (Name#TAG)", fontSize = 11.sp) },
                            modifier = Modifier.weight(1.8f),
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = AccentRed,
                                unfocusedBorderColor = BorderDark
                            )
                        )
                        OutlinedTextField(
                            value = regionInput,
                            onValueChange = { regionInput = it },
                            label = { Text("Region", fontSize = 11.sp) },
                            modifier = Modifier.weight(0.7f),
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = AccentRed,
                                unfocusedBorderColor = BorderDark
                            )
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    var showApiKey by remember { mutableStateOf(false) }
                    OutlinedTextField(
                        value = apiKeyInput,
                        onValueChange = {
                            apiKeyInput = it
                            prefs.henrikApiKey = it.trim()
                        },
                        label = { Text("HenrikDev API Key (dash.henrikdev.xyz)", fontSize = 11.sp) },
                        placeholder = { Text("HDEV-...", fontSize = 11.sp) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = privacyVisualTransformation(showApiKey),
                        trailingIcon = {
                            PrivacyEyeIconButton(revealed = showApiKey, onToggle = { showApiKey = !showApiKey })
                        },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = AccentPurple,
                            unfocusedBorderColor = BorderDark
                        )
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    // Sub-tab switcher
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { activeSubTab = 0 },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (activeSubTab == 0) AccentRed.copy(alpha = 0.2f) else Color.Transparent,
                                contentColor = if (activeSubTab == 0) AccentRed else TextMuted
                            ),
                            border = androidx.compose.foundation.BorderStroke(1.dp, if (activeSubTab == 0) AccentRed else BorderDark),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Default.SportsEsports, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("5v5 Match", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }

                        OutlinedButton(
                            onClick = { activeSubTab = 1 },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (activeSubTab == 1) KickGreen.copy(alpha = 0.2f) else Color.Transparent,
                                contentColor = if (activeSubTab == 1) KickGreen else TextMuted
                            ),
                            border = androidx.compose.foundation.BorderStroke(1.dp, if (activeSubTab == 1) KickGreen else BorderDark),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Default.Analytics, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Agent Analyzer", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        if (activeSubTab == 0) {
            // 3A. 5v5 Match Lookup Controls
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            syncPrefsFromInput()
                            isLoading = true
                            snapshot = snapshot.copy(statusMessage = "Fetching last 5v5 match & player stats...")
                            scope.launch {
                                snapshot = valoTrak.lookupLastMatch(riotIdInput, regionInput, apiKeyInput)
                                isLoading = false
                            }
                        },
                        enabled = !isLoading,
                        colors = ButtonDefaults.buttonColors(containerColor = AccentRed, contentColor = Color.White),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1.4f)
                    ) {
                        Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (isLoading) "Loading..." else "Lookup Last Match", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }

                    OutlinedButton(
                        onClick = {
                            snapshot = valoTrak.buildDemoSnapshot()
                        },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentBlue),
                        border = androidx.compose.foundation.BorderStroke(1.dp, AccentBlue.copy(alpha = 0.6f)),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Demo 5v5", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))
                Text(snapshot.statusMessage, fontSize = 11.sp, color = TextMuted)
            }

            if (snapshot.teammates.isNotEmpty() || snapshot.opponents.isNotEmpty()) {
                item {
                    Surface(
                        color = CardDark,
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, BorderDark),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp).fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("🗺️ ${snapshot.mapName} • ${snapshot.queueName}", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = TextMain)
                            Text("Region: ${snapshot.region}", fontSize = 11.sp, color = AccentBlue, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                if (snapshot.teammates.isNotEmpty()) {
                    item {
                        Text("ALLY TEAM", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = AccentBlue)
                    }
                    items(snapshot.teammates) { player ->
                        ValoPlayerCard(player, isAlly = true)
                    }
                }

                if (snapshot.opponents.isNotEmpty()) {
                    item {
                        Text("ENEMY TEAM", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = AccentRed)
                    }
                    items(snapshot.opponents) { player ->
                        ValoPlayerCard(player, isAlly = false)
                    }
                }
            }
        } else {
            // 3B. Agent Analyzer Controls
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val modes = listOf("competitive" to "Competitive", "unrated" to "Unrated", "swiftplay" to "Swiftplay", "" to "All Modes")
                        items(modes) { (param, label) ->
                            FilterChip(
                                selected = selectedMode == param,
                                onClick = { selectedMode = param },
                                label = { Text(label, fontSize = 11.sp) }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = thisActOnly,
                            onClick = { thisActOnly = true },
                            label = { Text("This Act", fontSize = 11.sp) }
                        )
                        FilterChip(
                            selected = !thisActOnly,
                            onClick = { thisActOnly = false },
                            label = { Text("All Matches", fontSize = 11.sp) }
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        Button(
                            onClick = {
                                syncPrefsFromInput()
                                isLoading = true
                                agentReport = agentReport.copy(
                                    statusMessage = "Analyzing matches & agent stats...",
                                    aiAnalysis = "",
                                    aiStatus = ""
                                )
                                scope.launch {
                                    val savedId = if (prefs.valorantName.isNotBlank() && prefs.valorantTag.isNotBlank()) {
                                        "${prefs.valorantName}#${prefs.valorantTag}"
                                    } else ""
                                    val knownPuuid = if (savedId.isNotBlank() && riotIdInput.trim().equals(savedId, ignoreCase = true)) {
                                        prefs.valorantPuuid
                                    } else ""

                                    var report = valoTrak.fetchAgentReport(
                                        riotIdInput = riotIdInput,
                                        regionInput = regionInput,
                                        modeParam = selectedMode.ifBlank { null },
                                        thisActOnly = thisActOnly,
                                        apiKey = apiKeyInput,
                                        knownPuuid = knownPuuid
                                    )
                                    if (report.totalMatches > 0) {
                                        if (prefs.nvidiaApiKey.isNotBlank()) {
                                            report = report.copy(aiStatus = "NVIDIA AI analyzing agent pool & consistency...")
                                            agentReport = report
                                            val aiRes = valoTrak.analyzeReportWithNvidiaAi(
                                                report = report,
                                                nvidiaApiKey = prefs.nvidiaApiKey,
                                                nvidiaModel = prefs.nvidiaModel
                                            )
                                            report = if (aiRes.isSuccess) {
                                                report.copy(
                                                    aiAnalysis = aiRes.getOrNull().orEmpty(),
                                                    aiStatus = "NVIDIA AI (${prefs.nvidiaModel.ifBlank { "nemotron-3.5" }})"
                                                )
                                            } else {
                                                report.copy(aiStatus = "NVIDIA AI: ${aiRes.exceptionOrNull()?.message ?: "Unavailable"}")
                                            }
                                        } else {
                                            report = report.copy(aiStatus = "Add your NVIDIA API key in the AI Bot tab for AI coaching.")
                                        }
                                    }
                                    agentReport = report
                                    isLoading = false
                                }
                            },
                            enabled = !isLoading,
                            colors = ButtonDefaults.buttonColors(containerColor = KickGreen, contentColor = Color.Black),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(if (isLoading) "Analyzing..." else "Analyze Agents", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }

                    Text(agentReport.statusMessage, fontSize = 11.sp, color = TextMuted)
                }
            }

            if (agentReport.totalMatches > 0) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = CardDark),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, BorderDark, RoundedCornerShape(14.dp))
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "${agentReport.riotId} • ${agentReport.totalMatches} Matches (${agentReport.totalWins}W-${agentReport.totalLosses}L)",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = TextMain
                            )
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                StatPill("Winrate", "${agentReport.overallWinrate.roundToInt()}%", if (agentReport.overallWinrate >= 50f) KickGreen else AccentOrange)
                                StatPill("K/D", String.format("%.2f", agentReport.overallKd), AccentBlue)
                                StatPill("ACS", "${agentReport.overallAcs.roundToInt()}", AccentPurple)
                                StatPill("ADR", "${agentReport.overallAdr.roundToInt()}", TextMain)
                                StatPill("HS%", "${agentReport.overallHsPct.roundToInt()}%", AccentRed)
                            }
                        }
                    }
                }

                if (agentReport.aiAnalysis.isNotBlank() || agentReport.aiStatus.isNotBlank()) {
                    item {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = CardDark),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, KickGreen.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                        ) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("🟢 NVIDIA AI COACH", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = KickGreen)
                                    if (agentReport.aiStatus.isNotBlank()) {
                                        Text(agentReport.aiStatus, fontSize = 10.sp, color = TextMuted)
                                    }
                                }
                                if (agentReport.aiAnalysis.isNotBlank()) {
                                    Text(agentReport.aiAnalysis, fontSize = 12.sp, color = TextMain, lineHeight = 17.sp)
                                }
                            }
                        }
                    }
                }

                if (agentReport.suggestions.isNotEmpty()) {
                    item {
                        Text("COACHING SUGGESTIONS", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = KickGreen)
                    }
                    items(agentReport.suggestions) { s ->
                        val accent = when (s.kind) {
                            ValoSuggestionKind.POSITIVE -> KickGreen
                            ValoSuggestionKind.TIP -> AccentBlue
                            ValoSuggestionKind.WARNING -> AccentOrange
                        }
                        Card(
                            colors = CardDefaults.cardColors(containerColor = CardDark),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text("${s.category} • ${s.title}", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = accent)
                                Spacer(modifier = Modifier.height(3.dp))
                                Text(s.detail, fontSize = 11.sp, color = TextMuted)
                            }
                        }
                    }
                }

                if (agentReport.agents.isNotEmpty()) {
                    item {
                        Text("AGENT BREAKDOWN", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = AccentBlue)
                    }
                    items(agentReport.agents) { ag ->
                        Card(
                            colors = CardDefaults.cardColors(containerColor = CardDark),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, BorderDark, RoundedCornerShape(12.dp))
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp).fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1.2f)) {
                                    Text(ag.agentName, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = TextMain)
                                    Text("${ag.role} • ${ag.games}G (${ag.wins}W-${ag.losses}L) • Cons ${ag.consistencyScore}", fontSize = 11.sp, color = TextMuted)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    StatPill("WR", "${ag.winrate.roundToInt()}%", if (ag.winrate >= 50f) KickGreen else AccentOrange)
                                    StatPill("K/D", String.format("%.2f", ag.kd), AccentBlue)
                                    StatPill("ACS", "${ag.acs.roundToInt()}", AccentPurple)
                                    StatPill("HS%", "${ag.hsPct.roundToInt()}%", TextMain)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ValoPlayerCard(player: ValoTrakPlayerEntry, isAlly: Boolean) {
    val s = player.stats
    val borderColor = if (player.isSelf) KickGreen else if (isAlly) AccentBlue.copy(alpha = 0.35f) else AccentRed.copy(alpha = 0.35f)
    Card(
        colors = CardDefaults.cardColors(containerColor = CardDark),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, borderColor, RoundedCornerShape(12.dp))
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (player.isSelf) "${player.riotId} (YOU)" else player.riotId,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        color = if (player.isSelf) KickGreen else TextMain
                    )
                    Text(
                        text = "${player.agentName}${if (player.agentRole.isNotBlank()) " • ${player.agentRole}" else ""}${if ((s?.accountLevel ?: 0) > 0) " • Lvl ${s?.accountLevel}" else ""}",
                        fontSize = 11.sp,
                        color = TextMuted
                    )
                }

                if (s != null) {
                    Surface(
                        color = AccentPurple.copy(alpha = 0.2f),
                        shape = RoundedCornerShape(8.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, AccentPurple)
                    ) {
                        Text(
                            text = "${s.agentRatingGrade} (${s.agentRatingScore})",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = AccentPurple,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
            }

            if (s != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    StatPill("Rank", "${s.currentRank} (${s.currentRr}RR)", AccentBlue)
                    StatPill("Peak", "${s.peakRank}${if (s.peakSeason.isNotBlank()) " ${s.peakSeason}" else ""}", AccentOrange)
                    StatPill("K/D", String.format("%.2f", s.kd), if (s.kd >= 1f) KickGreen else TextMain)
                    StatPill("WR", "${s.winrate.roundToInt()}%", if (s.winrate >= 50f) KickGreen else AccentOrange)
                    StatPill("ACS", "${s.acs.roundToInt()}", TextMain)
                }
            }
        }
    }
}

@Composable
private fun StatPill(label: String, value: String, valueColor: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, fontSize = 9.sp, color = TextMuted)
        Text(value, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = valueColor)
    }
}
