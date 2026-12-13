package com.megamaced.crate.testing

import android.content.SharedPreferences

/** A [SharedPreferences] held in memory, for code that stores through one. */
class InMemorySharedPreferences : SharedPreferences {
    val values = mutableMapOf<String, Any?>()

    /** Runs as each edit is applied, before it changes anything. */
    @Volatile var beforeCommit: () -> Unit = {}

    override fun getAll(): MutableMap<String, *> = values.toMutableMap()

    override fun getString(
        key: String,
        defValue: String?,
    ): String? = if (key in values) values[key] as String? else defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(
        key: String,
        defValues: MutableSet<String>?,
    ): MutableSet<String>? = if (key in values) values[key] as MutableSet<String>? else defValues

    override fun getInt(
        key: String,
        defValue: Int,
    ): Int = values[key] as Int? ?: defValue

    override fun getLong(
        key: String,
        defValue: Long,
    ): Long = values[key] as Long? ?: defValue

    override fun getFloat(
        key: String,
        defValue: Float,
    ): Float = values[key] as Float? ?: defValue

    override fun getBoolean(
        key: String,
        defValue: Boolean,
    ): Boolean = values[key] as Boolean? ?: defValue

    override fun contains(key: String): Boolean = key in values

    override fun edit(): SharedPreferences.Editor = Editor()

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit

    /** Applies like Android's: a clear() first, then the puts and removes, in order. */
    private inner class Editor : SharedPreferences.Editor {
        private var clear = false
        private val changes = mutableListOf<(MutableMap<String, Any?>) -> Unit>()

        private fun change(block: (MutableMap<String, Any?>) -> Unit) = apply { changes += block }

        override fun putString(
            key: String,
            value: String?,
        ) = change { it[key] = value }

        override fun putStringSet(
            key: String,
            values: MutableSet<String>?,
        ) = change { it[key] = values }

        override fun putInt(
            key: String,
            value: Int,
        ) = change { it[key] = value }

        override fun putLong(
            key: String,
            value: Long,
        ) = change { it[key] = value }

        override fun putFloat(
            key: String,
            value: Float,
        ) = change { it[key] = value }

        override fun putBoolean(
            key: String,
            value: Boolean,
        ) = change { it[key] = value }

        override fun remove(key: String) = change { it.remove(key) }

        override fun clear() = apply { clear = true }

        override fun commit(): Boolean {
            beforeCommit()
            if (clear) values.clear()
            changes.forEach { it(values) }
            return true
        }

        override fun apply() {
            commit()
        }
    }
}
