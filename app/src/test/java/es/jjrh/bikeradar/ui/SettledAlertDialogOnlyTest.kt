// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import es.jjrh.bikeradar.testutil.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every dialog in the app goes through [SettledAlertDialog], the one that
 * ignores the second tap of the double tap that opened it. A file that reaches
 * a Material3 dialog, sheet or menu, Compose's own `Dialog` or `Popup`, a
 * platform, AndroidX, AppCompat or Material Components dialog, sheet or
 * picker, a `DialogFragment`, a navigation `dialog` destination, or a popup
 * window, list popup, menu or spinner directly would open a window that does
 * not, and nothing else would notice.
 */
class SettledAlertDialogOnlyTest {

    private val rawDialog = Regex(
        """androidx\.compose\.material3\.(AlertDialog|BasicAlertDialog|ModalBottomSheet|DropdownMenu|ExposedDropdownMenuBox|DatePickerDialog|TimePickerDialog)\b""" +
            """|androidx\.compose\.ui\.window\.(Dialog|Popup)\b""" +
            """|android\.app\.(Dialog|AlertDialog|DatePickerDialog|TimePickerDialog|ProgressDialog|DialogFragment)\b""" +
            """|androidx\.appcompat\.app\.(AlertDialog|AppCompatDialog|AppCompatDialogFragment)\b""" +
            """|androidx\.activity\.ComponentDialog\b""" +
            """|androidx\.fragment\.app\.DialogFragment\b""" +
            """|androidx\.navigation\.compose\.dialog\b""" +
            """|com\.google\.android\.material\.(dialog|bottomsheet|datepicker|timepicker)\.""" +
            """|android\.widget\.(Popup(Window|Menu)|ListPopupWindow|Spinner)\b""" +
            """|androidx\.appcompat\.widget\.(PopupMenu|ListPopupWindow|AppCompatSpinner)\b""" +
            """|import\s+(androidx\.compose\.(material3|ui\.window)|android\.app|androidx\.appcompat\.(app|widget)|androidx\.activity|androidx\.fragment\.app|androidx\.navigation\.compose|android\.widget)\.\*""",
    )

    private val wrapperFile = "ui/SettledTaps.kt"

    private val sources: Map<String, String> by lazy {
        val root = RepoFiles.mainSource("MainActivity.kt").parentFile!!
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() }
    }

    @Test
    fun noFileButTheWrapperOpensARawDialog() {
        val offenders = sources.filter { (path, text) -> path != wrapperFile && rawDialog.containsMatchIn(text) }.keys.sorted()
        assertEquals(emptyList<String>(), offenders)
    }

    /** The scan saw the source tree and its pattern still matches a real import. */
    @Test
    fun theScanFindsTheWrappersOwnImport() {
        assertTrue("scanned ${sources.size} files", sources.size > 100)
        assertTrue(rawDialog.containsMatchIn(sources.getValue(wrapperFile)))
    }

    @Test
    fun theScanMatchesEachWindowThatBypassesTheWrapper() {
        val raw = listOf(
            "import androidx.compose.material3.AlertDialog",
            "import androidx.compose.material3.BasicAlertDialog",
            "import androidx.compose.material3.ModalBottomSheet",
            "import androidx.compose.material3.DropdownMenu",
            "import androidx.compose.material3.ExposedDropdownMenuBox",
            "import androidx.compose.material3.DatePickerDialog",
            "import androidx.compose.material3.TimePickerDialog",
            "import androidx.compose.ui.window.Dialog",
            "import androidx.compose.ui.window.Popup",
            "import android.app.Dialog",
            "import android.app.AlertDialog",
            "import android.app.DatePickerDialog",
            "import android.app.TimePickerDialog",
            "import android.app.ProgressDialog",
            "import android.app.DialogFragment",
            "import androidx.appcompat.app.AlertDialog",
            "import androidx.appcompat.app.AppCompatDialog",
            "import androidx.appcompat.app.AppCompatDialogFragment",
            "import androidx.activity.ComponentDialog",
            "import androidx.fragment.app.DialogFragment",
            "import androidx.navigation.compose.dialog",
            "import com.google.android.material.dialog.MaterialAlertDialogBuilder",
            "import com.google.android.material.bottomsheet.BottomSheetDialog",
            "import com.google.android.material.datepicker.MaterialDatePicker",
            "import com.google.android.material.timepicker.MaterialTimePicker",
            "import android.widget.PopupWindow",
            "import android.widget.PopupMenu",
            "import android.widget.ListPopupWindow",
            "import android.widget.Spinner",
            "import androidx.appcompat.widget.PopupMenu",
            "import androidx.appcompat.widget.ListPopupWindow",
            "import androidx.appcompat.widget.AppCompatSpinner",
            "import androidx.compose.material3.*",
            "import androidx.compose.ui.window.*",
            "import android.app.*",
            "import androidx.appcompat.app.*",
            "import androidx.appcompat.widget.*",
            "import androidx.activity.*",
            "import androidx.fragment.app.*",
            "import androidx.navigation.compose.*",
            "import android.widget.*",
        )
        assertEquals(emptyList<String>(), raw.filterNot { rawDialog.containsMatchIn(it) })
        val allowed = listOf(
            "import androidx.compose.ui.window.DialogProperties",
            "import androidx.compose.ui.window.PopupProperties",
            "import androidx.compose.material3.AlertDialogDefaults",
            "import android.app.Application",
            "import androidx.fragment.app.Fragment",
            "import android.widget.Toast",
            "import com.google.android.material.button.MaterialButton",
            "import android.widget.SpinnerAdapter",
            "import androidx.activity.ComponentActivity",
            "import androidx.navigation.compose.DialogNavigator",
            "import androidx.navigation.compose.composable",
            "import androidx.navigation.compose.currentBackStackEntryAsState",
        )
        assertEquals(emptyList<String>(), allowed.filter { rawDialog.containsMatchIn(it) })
    }
}
