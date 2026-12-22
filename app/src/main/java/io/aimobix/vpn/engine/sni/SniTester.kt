package io.aimobix.vpn.engine.sni

import android.content.Context
import io.aimobix.vpn.engine.proton.ProtonStore
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Runs the SNI tests outside the settings screen, so closing the section or leaving the screen
 * neither cancels a running test nor forgets its result.
 */
object SniTester {
    /** One finished test: a report, or the reason it could not run. */
    data class Outcome(val sni: String, val report: SniProbe.Report? = null, val error: String? = null)

    data class State(
        val running: String? = null,
        val step: SniProbe.Step = SniProbe.Step.DIRECT,
        val outcomes: Map<String, Outcome> = emptyMap(),
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** [key] is the button the result belongs to. With [apply] the best technique is saved. */
    @Synchronized
    fun start(context: Context, key: String, sni: String, strategies: List<SniShield.Strategy>, apply: Boolean) {
        if (_state.value.running != null) return
        val app = context.applicationContext
        _state.update { it.copy(running = key, step = SniProbe.Step.DIRECT, outcomes = it.outcomes - key) }
        scope.launch {
            val outcome = runCatching {
                val proton = runCatching {
                    ProtonStore.init(app)
                    ProtonStore.getServers().map { it.entryIp }.filter { it.isNotBlank() }.distinct()
                }.getOrDefault(emptyList())
                SniProbe.run(app, sni, proton, strategies) { step -> _state.update { it.copy(step = step) } }
            }.fold(
                onSuccess = { report ->
                    if (apply) report.strategy?.let { SniShield.save(app, SniShield.load(app).copy(strategy = it)) }
                    AppLog.info(LogCategory.NET, "SNI test $sni · ${strategies.joinToString(",") { it.id }} · " +
                        "name=${report.name} · " + report.results.joinToString(" · ") { "${it.method}: ${it.without} → ${it.with}" })
                    Outcome(sni, report)
                },
                onFailure = {
                    AppLog.warn(LogCategory.NET, "SNI test failed: ${it.message}")
                    Outcome(sni, error = it.message ?: it.javaClass.simpleName)
                },
            )
            _state.update { it.copy(running = null, outcomes = it.outcomes + (key to outcome)) }
        }
    }
}
