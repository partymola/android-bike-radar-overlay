// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.ClipboardManager
import android.content.ContextWrapper
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.LinkEventJournal
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.SyntheticScenarioService
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The connection log is read off the main thread, since a file that hangs
 *  holds every reader. */
@RunWith(RobolectricTestRunner::class)
class DebugScreenJournalReadTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()

    @After
    fun restoreCryptorFactory() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    @Test
    fun theConnectionLogIsShownAndCopiedWithNoReadOnTheMainThread() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        File(app.getExternalFilesDir(null), LinkEventJournal.JOURNAL_DIR).deleteRecursively()
        LinkEventJournal({ app.getExternalFilesDir(null) }).log("radar V2 stream live")
        val readBy = CopyOnWriteArrayList<Thread>()
        composeRule.setContent {
            val base = LocalContext.current
            val ctx = remember {
                object : ContextWrapper(base) {
                    override fun getExternalFilesDir(type: String?): File? {
                        if (Throwable().stackTrace.any { "LinkEventJournal" in it.className }) readBy += Thread.currentThread()
                        return super.getExternalFilesDir(type)
                    }
                }
            }
            CompositionLocalProvider(LocalContext provides ctx) {
                DebugScreen(navController = rememberNavController(), prefs = remember { Prefs(app) })
            }
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText(app.getString(R.string.debug_link_journal, 1)).fetchSemanticsNodes().isNotEmpty()
        }
        val shown = readBy.size

        composeRule.onNodeWithText(app.getString(R.string.debug_copy_diagnostic_bundle)).performScrollTo().performClick()
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        composeRule.waitUntil(5_000) {
            clipboard.primaryClip?.getItemAt(0)?.text?.contains("radar V2 stream live") == true
        }
        assertEquals("one read for the copy", shown + 1, readBy.size)
        assertEquals(0, readBy.count { it === Looper.getMainLooper().thread })
    }

    /** Else a scenario that is running would show a button to start it. */
    @Test
    fun aConnectionLogThatHangsLeavesTheRestOfTheScreenFollowingItsServices() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        val hung = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            composeRule.setContent {
                val base = LocalContext.current
                val ctx = remember {
                    object : ContextWrapper(base) {
                        override fun getExternalFilesDir(type: String?): File? {
                            if (Throwable().stackTrace.any { "LinkEventJournal" in it.className }) {
                                hung.countDown()
                                release.await(30, TimeUnit.SECONDS)
                            }
                            return super.getExternalFilesDir(type)
                        }
                    }
                }
                CompositionLocalProvider(LocalContext provides ctx) {
                    DebugScreen(navController = rememberNavController(), prefs = remember { Prefs(app) })
                }
            }
            composeRule.waitUntil(5_000) { hung.count == 0L }
            composeRule.onNodeWithText(app.getString(R.string.debug_synthetic)).assertExists()
            SyntheticScenarioService.isRunning = true
            val stop = app.getString(R.string.debug_stop_synthetic)
            composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText(stop).fetchSemanticsNodes().isNotEmpty() }
            assertEquals("the log still hangs", 1L, release.count)
        } finally {
            SyntheticScenarioService.isRunning = false
            release.countDown()
        }
    }
}
