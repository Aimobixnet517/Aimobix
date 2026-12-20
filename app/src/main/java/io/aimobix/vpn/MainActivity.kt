package io.aimobix.vpn

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import io.aimobix.vpn.service.AimobixVpnService
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.ui.AimobixRoot
import io.aimobix.vpn.ui.theme.AimobixColors
import io.aimobix.vpn.ui.theme.AimobixTheme
import io.aimobix.vpn.ui.theme.AimobixThemePalettes

class MainActivity : ComponentActivity() {

    private var pendingMethodId: String? = null
    private var pendingSmartRouting: Boolean = true
    private var notificationPrompted: Boolean = false

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val method = pendingMethodId
        pendingMethodId = null
        // The user may have cancelled while the system permission dialog was open.
        if (method == null) return@registerForActivityResult
        if (result.resultCode == RESULT_OK) {
            ConnectTrace.record("VPN permission granted (RESULT_OK)")
            safeStartVpn(method, pendingSmartRouting)
        } else {
            val msg = "VPN permission canceled or denied (code=${result.resultCode})"
            ConnectTrace.record(msg)
            VpnStateBus.setError(msg)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Foreground VPN works cleanly even if user skips notification banner. */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val dataRoot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) dataDir else filesDir
        ConnectTrace.attachStorage(filesDir, dataRoot)

        val app = application as AimobixApp
        // Also promote any queued "بعداً" theme on a fresh Activity launch (e.g. Back-exit + reopen without OS kill)
        if (savedInstanceState == null) {
            val promoted = app.preferencesStore.consumePendingThemeIfAny()
            val resolved = AimobixThemePalettes.resolve(app.preferencesStore.settings.value)
            AimobixColors.applyPalette(resolved)
            if (promoted) {
                io.aimobix.vpn.ui.theme.AppIconSwitcher.applyIconForPalette(this, resolved)
            }
        } else {
            AimobixColors.applyPalette(AimobixThemePalettes.resolve(app.preferencesStore.settings.value))
        }

        setContent {
            val appSettings by app.preferencesStore.settings.collectAsState()
            val activePalette = AimobixThemePalettes.resolve(appSettings)
            AimobixTheme(palette = activePalette) {
                AimobixRoot(
                    preferencesStore = app.preferencesStore,
                    publicIpService = app.publicIpService,
                    engineUpdateRepository = app.engineUpdateRepository,
                    onSplashFinished = {
                        // Warm up native core & request notification permission only after splash completes.
                        ConnectTrace.record("Splash finished; scheduling warm-up")
                        AimobixVpnService.warmUp(this)
                        maybeRequestNotificationPermission()
                    },
                    onRequestConnect = { methodId, smartRouting ->
                        ConnectTrace.startAttempt(
                            "Tap A (method=$methodId, smart=$smartRouting, sdk=${Build.VERSION.SDK_INT})"
                        )
                        VpnStateBus.setConnecting(methodId, "Preparing VPN…")

                        val prepareResult = runCatching { VpnService.prepare(this) }
                        if (prepareResult.isFailure) {
                            val err = prepareResult.exceptionOrNull()!!
                            val msg = "VpnService.prepare failed: ${err::class.java.simpleName}: ${err.message}"
                            ConnectTrace.record(msg)
                            VpnStateBus.setError(msg)
                            return@AimobixRoot
                        }

                        val prepareIntent = prepareResult.getOrNull()
                        if (prepareIntent != null) {
                            ConnectTrace.record("VpnService.prepare -> consent dialog")
                            VpnStateBus.updateDetail("Waiting for VPN permission…")
                            pendingMethodId = methodId
                            pendingSmartRouting = smartRouting
                            runCatching { vpnPermissionLauncher.launch(prepareIntent) }
                                .onFailure { t ->
                                    pendingMethodId = null
                                    val msg = "Cannot open VPN dialog: ${t::class.java.simpleName}: ${t.message}"
                                    ConnectTrace.record(msg)
                                    VpnStateBus.setError(msg)
                                }
                        } else {
                            ConnectTrace.record("VpnService.prepare -> already granted")
                            safeStartVpn(methodId, smartRouting)
                        }
                    },
                    onRequestDisconnect = {
                        // A pending permission result must not restart a cancelled attempt.
                        pendingMethodId = null
                        ConnectTrace.record("Disconnect requested")
                        VpnStateBus.setDisconnecting()
                        runCatching { AimobixVpnService.stop(this) }
                            .onFailure { t ->
                                val msg = "Stop dispatch failed: ${t::class.java.simpleName}: ${t.message}"
                                ConnectTrace.record(msg)
                                VpnStateBus.setError(msg)
                            }
                    },
                    onOpenExternalUrl = { url ->
                        runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        }
                    },
                )
            }
        }
    }

    private fun safeStartVpn(methodId: String, smartRouting: Boolean) {
        VpnStateBus.setConnecting(methodId, "Starting VPN service…")
        ConnectTrace.record("Dispatching AimobixVpnService.start")
        runCatching {
            AimobixVpnService.start(this, methodId, smartRouting)
        }.onFailure { t ->
            val msg = "Service start failed: ${t::class.java.simpleName}: ${t.message}"
            ConnectTrace.record(msg)
            VpnStateBus.setError(msg)
        }
    }

    private fun maybeRequestNotificationPermission() {
        if (notificationPrompted) return
        notificationPrompted = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                runCatching {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
    }
}
