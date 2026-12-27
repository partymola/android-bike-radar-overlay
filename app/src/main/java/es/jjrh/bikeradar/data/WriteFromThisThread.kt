// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.data

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.os.Looper

/** `commit()` off the main thread, `apply()` on it. Android makes the main
 *  thread, which decides the alerts, wait for every `apply()` still being
 *  written as a service takes a command, so work moved off it to keep a slow
 *  disk away must not leave one behind. For an edit made on either
 *  (`AttentionStoreTest.onlyASaveOffTheMainThreadIsWrittenBeforeItReturns`,
 *  `RestartDebtPrefsTest.onlyOneSettledOffTheMainThreadIsWrittenBeforeItReturns`). */
@SuppressLint("ApplySharedPref")
internal fun SharedPreferences.Editor.writeFromThisThread() {
    if (Looper.myLooper() == Looper.getMainLooper()) apply() else commit()
}
