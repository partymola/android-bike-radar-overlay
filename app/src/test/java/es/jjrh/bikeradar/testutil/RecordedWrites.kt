// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.testutil

import android.content.SharedPreferences
import java.util.concurrent.CopyOnWriteArrayList

/** [real], noting whether each edit was a "commit" or an "apply". */
class RecordedWrites(private val real: SharedPreferences) : SharedPreferences by real {

    val writes = CopyOnWriteArrayList<String>()

    override fun edit(): SharedPreferences.Editor = Editor(real.edit())

    private inner class Editor(private val edit: SharedPreferences.Editor) : SharedPreferences.Editor {
        override fun putString(key: String?, value: String?) = also { edit.putString(key, value) }
        override fun putStringSet(key: String?, values: MutableSet<String>?) = also { edit.putStringSet(key, values) }
        override fun putInt(key: String?, value: Int) = also { edit.putInt(key, value) }
        override fun putLong(key: String?, value: Long) = also { edit.putLong(key, value) }
        override fun putFloat(key: String?, value: Float) = also { edit.putFloat(key, value) }
        override fun putBoolean(key: String?, value: Boolean) = also { edit.putBoolean(key, value) }
        override fun remove(key: String?) = also { edit.remove(key) }
        override fun clear() = also { edit.clear() }

        override fun commit(): Boolean {
            writes += "commit"
            return edit.commit()
        }

        override fun apply() {
            writes += "apply"
            edit.apply()
        }
    }
}
