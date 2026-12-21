// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.testutil

import android.os.Looper
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.robolectric.Shadows.shadowOf

/**
 * The first test ends with a text field focused, and the second, run after it
 * in the same test JVM, needs `AndroidUiDispatcher.Main` to run what it is
 * given. Without [ComposeTeardownDrain] the second fails.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class ComposeTeardownDrainTest {

    @get:Rule(order = 0)
    val drain = ComposeTeardownDrain()

    @get:Rule(order = 1)
    val compose = createComposeRule()

    @Test
    fun aTestEndsWithATextFieldFocused() {
        compose.setContent { OutlinedTextField(value = "", onValueChange = {}, modifier = Modifier.testTag("field")) }
        compose.onNodeWithTag("field").performClick()
        compose.onNodeWithTag("field").assertIsFocused()
    }

    @Test
    fun theNextTestStillRunsWorkOnTheMainUiDispatcher() {
        var ran = false
        CoroutineScope(AndroidUiDispatcher.Main).launch { ran = true }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("AndroidUiDispatcher.Main ran nothing", ran)
    }
}
