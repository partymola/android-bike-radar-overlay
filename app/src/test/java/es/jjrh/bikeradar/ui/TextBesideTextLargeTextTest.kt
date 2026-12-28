// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.res.Configuration
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.BatteryEntry
import es.jjrh.bikeradar.EBikeStage
import es.jjrh.bikeradar.HaHealth
import es.jjrh.bikeradar.HaStatus
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Locale

/**
 * Texts that share a line, in English, Spanish and Polish, at 360 and 411 dp and
 * text sizes up to 2x:
 * - Quick Status and the Radar and Dashcam screens: the battery percentage
 *   keeps its full size, and the device's state does too or wraps between words.
 * - Quick Status, in English at 2x: each chip's texts are in its own traversal
 *   group.
 * - Setup's pairing step: the Optional mark keeps its full size, each Paired
 *   chip is one line at its full size, the dashcam title breaks between words
 *   only, and so do the camera buttons' labels, each at least as wide as its
 *   longest word.
 * - Debug: two headings leave room for their arrow, Delete all keeps its full
 *   size and the capture logs heading breaks between words only.
 * - The Bluetooth off banner's title and action break between words only.
 * - The home rows' names and states are never cut short and break between
 *   words only.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class TextBesideTextLargeTextTest {

    @get:Rule val composeRule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()

    private data class Shown(val lang: String, val width: Int, val scale: Float, val name: String)

    private var shown by mutableStateOf<Shown?>(null)
    private var content: @Composable () -> Unit = {}

    @Test
    fun theQuickStatusChipsKeepStateAndBatteryWhole() {
        val states = listOf(
            DeviceLinkState.NOT_PAIRED to DeviceLinkState.NOT_PAIRED,
            DeviceLinkState.LIVE to DeviceLinkState.LIVE,
            DeviceLinkState.LIMITED to DeviceLinkState.NO_SIGNAL,
            DeviceLinkState.CONNECTING to DeviceLinkState.LIVE,
            DeviceLinkState.NO_SIGNAL to DeviceLinkState.NO_SIGNAL,
        )
        val lost = mutableListOf<String>()
        host()
        for ((radar, cam) in states) {
            content = { SettingsHome(radar, cam) }
            forEachCase("$radar/$cam") { case ->
                val res = resources(case.lang)
                val texts = listOf(res.getString(radarLinkLabel(radar)), res.getString(dashcamLinkLabel(cam)))
                val batteries = listOf(radar, cam).count { it.isDelivering }
                // Both chips may read the same, and the radar's comes first.
                val nth = texts.indices.map { i -> texts.take(i).count { it == texts[i] } }
                val wide = show(case.copy(width = WIDE))
                val wideSizes = texts.indices.map { wide.all(texts[it])[nth[it]].size }
                val batteryWide = wide.all("100%").firstOrNull()?.size
                val narrow = show(case)
                val tops = listOf(R.string.settings_home_chip_radar, R.string.settings_home_chip_cam)
                    .map { chip(res.getString(it)).positionInRoot.y }
                if (tops[0] != tops[1]) lost += "$case: chip tops $tops"
                texts.forEachIndexed { i, text ->
                    val node = narrow.all(text)[nth[i]]
                    // A state may take more lines, between words only.
                    val wrapped = node.size.height > wideSizes[i].height && node.brokenWord() == null
                    if (node.size != wideSizes[i] && !wrapped) lost += "$case: \"$text\" ${node.size} for ${wideSizes[i]}"
                }
                val found = narrow.all("100%").take(batteries)
                assertEquals("$case", batteries, found.size)
                found.forEach { if (it.size != batteryWide) lost += "$case: 100% ${it.size} for $batteryWide" }
            }
        }
        assertEquals("", lost.joinToString("\n"))
    }

    @Test
    fun eachQuickStatusChipKeepsItsBatteryInItsOwnTraversalGroup() {
        content = { SettingsHome(DeviceLinkState.LIVE, DeviceLinkState.LIVE) }
        host()
        show(Shown("en", 360, 2f, "groups"))
        assertEquals(listOf("Radar", "Live", "100%"), chip("Radar").texts())
        assertEquals(listOf("Cam", "Live", "100%"), chip("Cam").texts())
    }

    @Test
    fun theRadarAndDashcamScreensKeepStateAndBatteryWhole() {
        val screens = listOf<Triple<String, DeviceLinkState, @Composable () -> Unit>>(
            Triple("dashcam", DeviceLinkState.LIVE, { Dashcam() }),
            Triple("radar live", DeviceLinkState.LIVE, { Radar(DeviceLinkState.LIVE) }),
            Triple("radar limited", DeviceLinkState.LIMITED, { Radar(DeviceLinkState.LIMITED) }),
        )
        val lost = mutableListOf<String>()
        host()
        for ((name, link, screen) in screens) {
            content = screen
            forEachCase(name) { case ->
                val label = if (name == "dashcam") dashcamLinkLabel(link) else radarLinkLabel(link)
                val state = resources(case.lang).getString(label)
                val wide = show(case.copy(width = WIDE))
                val wideState = wide.first(state).size
                val wideBattery = wide.first("100%").size
                val narrow = show(case)
                val node = narrow.first(state)
                val wrapped = node.size.height > wideState.height && node.brokenWord() == null
                if (node.size != wideState && !wrapped) lost += "$case: \"$state\" ${node.size} for $wideState"
                val battery = narrow.first("100%").size
                if (battery != wideBattery) lost += "$case: 100% $battery for $wideBattery"
            }
        }
        assertEquals("", lost.joinToString("\n"))
    }

    @Test
    fun thePairingStepKeepsItsOptionalMarkWhole() {
        val lost = mutableListOf<String>()
        host()
        for (ownership in DashcamOwnership.entries) {
            content = { Pairing(ownership) }
            forEachCase("$ownership") { case ->
                val res = resources(case.lang)
                val mark = res.getString(R.string.common_optional).uppercase()
                val title = res.getString(R.string.onboarding_pair_dashcam_title)
                val wideMark = show(case.copy(width = WIDE)).first(mark).size
                val narrow = show(case)
                val size = narrow.first(mark).size
                if (size != wideMark) lost += "$case: mark $size for $wideMark"
                narrow.first(title).brokenWord()?.let { lost += "$case: title $it" }
                // The radar's card reads paired, and so does a picked camera's.
                val chips = listOfNotNull(
                    res.getString(R.string.ui_chip_paired),
                    res.getString(R.string.ui_chip_paired_cam).takeIf { ownership == DashcamOwnership.YES },
                )
                for (chip in chips.distinct()) {
                    val wide = show(case.copy(width = WIDE)).all(chip).map { it.size }
                    val found = show(case).all(chip)
                    assertEquals("$case", chips.count { it == chip }, found.size)
                    found.forEachIndexed { i, node ->
                        if (node.size != wide[i] || node.layout().lineCount != 1) {
                            lost += "$case: \"$chip\" ${node.size} for ${wide[i]}"
                        }
                    }
                }
            }
        }
        assertEquals("", lost.joinToString("\n"))
    }

    @Test
    fun thePairingStepKeepsItsCameraButtonsWordsWhole() {
        val pick = R.string.onboarding_pair_pick_device
        val change = R.string.onboarding_pair_change_device
        val have = R.string.onboarding_pair_dashcam_have_one
        val dont = R.string.onboarding_pair_dont_have_one
        val states = listOf(
            Triple(DashcamOwnership.UNANSWERED, null, listOf(pick, dont)),
            Triple(DashcamOwnership.YES, "AA:BB:CC:DD:EE:FF", listOf(change, dont)),
            Triple(DashcamOwnership.YES, null, listOf(pick, dont)),
            Triple(DashcamOwnership.NO, null, listOf(have)),
        )
        val lost = mutableListOf<String>()
        host()
        for ((ownership, mac, buttons) in states) {
            content = { Pairing(ownership, mac) }
            forEachCase("$ownership/${mac != null}", scales = listOf(1f, 1.15f, 1.3f, 1.5f, 2f)) { case ->
                val res = resources(case.lang)
                val screen = show(case)
                for (button in buttons) {
                    val label = res.getString(button)
                    val node = screen.first(label)
                    node.brokenWord()?.let { lost += "$case: \"$label\" $it" }
                    val word = node.layout().multiParagraph.intrinsics.minIntrinsicWidth
                    if (node.size.width < word.toInt()) lost += "$case: \"$label\" ${node.size.width} wide for $word"
                }
            }
        }
        assertEquals("", lost.joinToString("\n"))
    }

    @Test
    fun theDebugHeadingsLeaveRoomForTheirArrow() {
        val lost = mutableListOf<String>()
        val prefs = Prefs(app)
        content = { DebugScreen(navController = rememberNavController(), prefs = prefs) }
        host()
        forEachCase("debug") { case ->
            val res = resources(case.lang)
            val screen = show(case)
            for (id in listOf(R.string.debug_link_journal, R.string.debug_radar_state_log)) {
                // The count moves with the radar's state, so it is left out.
                val words = res.getString(id, 0).substringBefore('(')
                val heading = screen.single { node ->
                    node.config[SemanticsProperties.Text].joinToString("") { it.text }.startsWith(words)
                }
                // The row pads 20 dp a side and the arrow is 18 dp.
                val room = (case.width - 40 - 18) * DENSITY
                if (heading.size.width > room) lost += "$case: \"$words\" ${heading.size.width} in $room"
            }
        }
        assertEquals("", lost.joinToString("\n"))
    }

    @Test
    fun theCaptureLogHeadingAndDeleteAllStayWhole() {
        val lost = mutableListOf<String>()
        val log = File(app.cacheDir, "bike-radar-capture-a.log").apply { writeText("a") }
        content = { Column { DebugCaptureLogList(logFiles = listOf(log), onShare = {}, onDelete = {}, onDeleteAll = {}) } }
        host()
        forEachCase("logs") { case ->
            val res = resources(case.lang)
            val button = res.getString(R.string.debug_delete_all)
            val wide = show(case.copy(width = WIDE)).first(button).size
            val narrow = show(case)
            val size = narrow.first(button).size
            if (size != wide) lost += "$case: \"$button\" $size for $wide"
            narrow.first(res.getString(R.string.debug_capture_logs_header)).brokenWord()
                ?.let { lost += "$case: heading $it" }
        }
        assertEquals("", lost.joinToString("\n"))
    }

    /** What the home rows are given, to reach every word each row can show. */
    private data class HomeRows(
        val name: String,
        val ha: HaStatus,
        val eBike: EBikeStage = EBikeStage.NOT_STARTED,
        val eBikeReceiving: Boolean = false,
        val scanning: Boolean = true,
        val paired: Boolean = true,
        val fresh: Boolean = false,
        val limited: Boolean = false,
        val connecting: Boolean = false,
    )

    /** The landscape column of a 640 dp wide phone is 50 dp under 360. */
    @Test
    fun theHomeRowsWordsAreWholeAndBreakBetweenWords() {
        val states = listOf(
            HomeRows("stopped", HaStatus.NOT_CONFIGURED, scanning = false),
            HomeRows("unpaired", HaStatus.CONFIGURED, EBikeStage.NOT_PERMITTED, paired = false),
            HomeRows("live", HaStatus.READY, EBikeStage.RECEIVING, eBikeReceiving = true, fresh = true),
            HomeRows("limited", HaStatus.UNREACHABLE, EBikeStage.NO_BONDED_BIKE, fresh = true, limited = true),
            HomeRows("connecting", HaStatus.READY, EBikeStage.WAITING, connecting = true),
            HomeRows("silent", HaStatus.READY),
        )
        val lost = mutableListOf<String>()
        host()
        for (state in states) {
            content = {
                SystemCard(
                    radarFresh = state.fresh,
                    radarLimited = state.limited,
                    radarConnecting = state.connecting,
                    hasBond = state.paired,
                    btEnabled = true,
                    dashcamOwned = true,
                    dashcamFresh = state.fresh,
                    dashcamPaired = state.paired,
                    radarBattery = null,
                    dashcamBattery = null,
                    haStatus = state.ha,
                    ebikeEnabled = true,
                    ebikeStage = state.eBike,
                    ebikeReceiving = state.eBikeReceiving,
                    scanning = state.scanning,
                    onRowClick = {},
                )
            }
            for (inset in listOf(32, 50)) {
                forEachCase("home rows ${state.name}", inset = inset) { case ->
                    val texts = show(case)
                    // The heading, then a name and a state for each of four rows.
                    assertEquals("$case", 9, texts.size)
                    for (node in texts) {
                        val layout = node.layout()
                        if (layout.isLineEllipsized(layout.lineCount - 1)) lost += "$case: \"${node.text()}\" cut short"
                        node.brokenWord()?.let { lost += "$case: \"${node.text()}\" $it" }
                    }
                }
            }
        }
        assertEquals("", lost.joinToString("\n"))
    }

    @Test
    fun theBluetoothBannerBreaksNoWordOfItsTitle() {
        val lost = mutableListOf<String>()
        content = { BluetoothOffBanner(onTap = {}) }
        host()
        // The screens that show the banner pad it 16 dp a side.
        forEachCase("banner", inset = 32) { case ->
            val res = resources(case.lang)
            val screen = show(case)
            screen.first(res.getString(R.string.main_bt_banner_title)).brokenWord()?.let { lost += "$case: title $it" }
            screen.first(res.getString(R.string.main_bt_banner_action)).brokenWord()?.let { lost += "$case: action $it" }
        }
        assertEquals("", lost.joinToString("\n"))
    }

    private fun forEachCase(
        name: String,
        inset: Int = 0,
        scales: List<Float> = listOf(1f, 1.3f, 1.5f, 2f),
        check: (Shown) -> Unit,
    ) {
        for (lang in listOf("en", "es", "pl")) {
            for (width in listOf(411, 360)) {
                for (scale in scales) check(Shown(lang, width - inset, scale, name))
            }
        }
    }

    private fun resources(lang: String) = localised(lang).resources

    private fun localised(lang: String) = app.createConfigurationContext(
        Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(lang)) },
    )

    private fun host() {
        composeRule.setContent {
            val case = shown ?: return@setContent
            val context = remember(case.lang) { localised(case.lang) }
            // Found through the context otherwise, which is replaced below.
            val results = checkNotNull(LocalActivityResultRegistryOwner.current)
            CompositionLocalProvider(
                LocalActivityResultRegistryOwner provides results,
                LocalContext provides context,
                LocalConfiguration provides context.resources.configuration,
                LocalResources provides context.resources,
                LocalDensity provides Density(LocalDensity.current.density, case.scale),
            ) {
                key(case) {
                    UiTheme {
                        Box(Modifier.requiredWidth(case.width.dp)) { content() }
                    }
                }
            }
        }
    }

    /** Every printed text on the screen for [case], in reading order. */
    private fun show(case: Shown): List<SemanticsNode> {
        composeRule.runOnIdle { shown = case }
        composeRule.waitForIdle()
        val texts = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            if (node.config.getOrNull(SemanticsProperties.Text) != null) texts += node
            node.children.forEach(::walk)
        }
        walk(composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode())
        return texts
    }

    private fun SemanticsNode.text() = config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    private fun List<SemanticsNode>.all(text: String) = filter { it.text() == text }

    /** The smallest traversal group that has [label] as a child, so never a
     *  larger group that also holds other rows. */
    private fun chip(label: String): SemanticsNode {
        val groups = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            if (node.config.getOrNull(SemanticsProperties.IsTraversalGroup) == true &&
                node.children.any { it.text() == label }
            ) {
                groups += node
            }
            node.children.forEach(::walk)
        }
        walk(composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode())
        return groups.minByOrNull { it.size.height } ?: error("no group holds \"$label\"")
    }

    private fun SemanticsNode.texts() = children.mapNotNull { it.text() }

    private fun List<SemanticsNode>.first(text: String) = all(text).firstOrNull() ?: error("no \"$text\" on screen")

    private fun SemanticsNode.layout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
        return results.single()
    }

    /** The first line that ends inside a word, or null. */
    private fun SemanticsNode.brokenWord(): String? {
        val layout = layout()
        val text = layout.layoutInput.text.text
        return (0 until layout.lineCount - 1)
            .map { text.substring(layout.getLineStart(it), layout.getLineEnd(it)) }
            .firstOrNull { !it.last().isWhitespace() && it.last() != '-' }
            ?.let { "breaks after \"$it\"" }
    }

    @Composable
    private fun SettingsHome(radar: DeviceLinkState, cam: DeviceLinkState) {
        SettingsMenuBody(
            navController = rememberNavController(),
            devUnlocked = false,
            prefsSnap = SnapshotFixtures.defaultPrefsSnapshot().copy(
                dashcamOwnership = DashcamOwnership.YES,
                dashcamMac = "AA:BB:CC:DD:EE:FF",
            ),
            btEnabled = true,
            missingPermission = null,
            radarLink = radar,
            dashcamLink = cam,
            radarBattery = BatteryEntry("radar", "Tail Unit 8", 100, readAtMs = 1_000L),
            dashcamBattery = BatteryEntry("front_cam_2", "Front Cam 2", 100, readAtMs = 1_000L),
            ebikeReceiving = false,
            ebikeStage = EBikeStage.NOT_STARTED,
            haConfigured = false,
            haHealth = HaHealth.Unknown,
            permissionsGrantedCount = 3,
            permissionsRequiredMissing = 0,
            permissionsTotal = 3,
            radarGrants = emptyList(),
        )
    }

    @Composable
    private fun Pairing(ownership: DashcamOwnership, dashcamMac: String? = "AA:BB:CC:DD:EE:FF") {
        PairingStepContent(
            radarBonded = true,
            radarLocalName = "Tail Unit 8",
            radarMac = "AA:BB:CC:DD:EE:01",
            dashcamOwnership = ownership,
            dashcamMac = dashcamMac,
            dashcamDisplayName = "Front Cam 2",
            onOpenBluetoothSettings = {},
            onPickDashcam = {},
            onDashcamSkip = {},
            onDashcamReclaim = {},
            onFinish = {},
        )
    }

    @Composable
    private fun Dashcam() {
        SettingsDashcamContent(
            scanning = true,
            navController = rememberNavController(),
            ownership = DashcamOwnership.YES,
            dashcamMac = "AA:BB:CC:DD:EE:FF",
            dashcamDisplayName = "Front Cam 2",
            dashcamWarnWhenOff = true,
            dashcamConnected = true,
            bluetoothOn = true,
            missing = null,
            onGrantPermissions = {},
            onOpenBluetoothSettings = {},
            dashcamBatteryPct = 100,
            walkAwayAlarmEnabled = false,
            walkAwayThreshold = 30,
            canBypassDnd = false,
            onOwnershipChange = {},
            onClearSavedClick = {},
            onPickDeviceClick = {},
            onWarnWhenOffChange = {},
            onWalkAwayEnabledChange = {},
            onWalkAwayThresholdChange = {},
            onWalkAwayThresholdFinished = {},
            onOverrideDndClick = {},
        )
    }

    @Composable
    private fun Radar(link: DeviceLinkState) {
        SettingsRadarDeviceContent(
            onBack = {},
            bonded = emptyList(),
            chosenMac = null,
            activeName = "Tail Unit 8",
            link = link,
            batteryPct = 100,
            offerChooser = false,
        )
    }

    private companion object {
        const val WIDE = 1000
        const val DENSITY = 3
    }
}
