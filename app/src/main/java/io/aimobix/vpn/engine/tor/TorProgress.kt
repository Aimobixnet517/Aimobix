package io.aimobix.vpn.engine.tor

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Actual Tor bootstrap progress for this attempt, not a probability of success. */
internal object TorProgress {
    data class Entry(val percent: Int, val status: String, val detail: String = "")
    private val mutable = MutableStateFlow<Map<String, Entry>>(emptyMap())
    val entries = mutable.asStateFlow()
    fun reset() { mutable.value = emptyMap() }
    fun update(mode: String, percent: Int, status: String) {
        mutable.update { it + (mode to Entry(percent.coerceIn(0, 100), status)) }
    }
    fun fail(mode: String, detail: String) {
        mutable.update { it + (mode to Entry(it[mode]?.percent ?: 0, "failed", detail.take(160))) }
    }
}
