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
import io.aimobix.vpn.service.AimobixVpnService
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.ui.AimobixRoot
import io.aimobix.vpn.ui.theme.AimobixTheme

class MainActivity : ComponentActivity() {

    private var pendingMethodId: String? = null
    private var pendingSmartRouting: Boolean = true
    private var notificationPrompted: Boolean = false

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val method = pendingMethodId
        pendingMethodId = null
        if (result.resultCode == RESULT_OK && method != null) {
            safeStartVpn(method, pendingSmartRouting)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Foreground VPN works cleanly even if user skips notification banner. */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val app = application as AimobixApp

        setContent {
            AimobixTheme {
                AimobixRoot(
                    preferencesStore = app.preferencesStore,
                    publicIpService = app.publicIpService,
                    engineUpdateRepository = app.engineUpdateRepository,
                    onSplashFinished = {
                        // Warm up native core & request notification permission only after splash completes.
                        AimobixVpnService.warmUp(this)
                        maybeRequestNotificationPermission()
                    },
                    onRequestConnect = { methodId, smartRouting ->
                        val prepareIntent = runCatching { VpnService.prepare(this) }
                            .onFailure { t ->
                                VpnStateBus.setError(t.message ?: t::class.java.simpleName)
                            }
                            .getOrNull()
                        if (prepareIntent != null) {
                            pendingMethodId = methodId
                            pendingSmartRouting = smartRouting
                            runCatching { vpnPermissionLauncher.launch(prepareIntent) }
                                .onFailure { t ->
                                    pendingMethodId = null
                                    VpnStateBus.setError(t.message ?: t::class.java.simpleName)
                                }
                        } else {
                            safeStartVpn(methodId, smartRouting)
                        }
                    },
                    onRequestDisconnect = {
                        runCatching { AimobixVpnService.stop(this) }
                            .onFailure { t -> VpnStateBus.setError(t.message ?: t::class.java.simpleName) }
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
        VpnStateBus.setConnecting(methodId)
        runCatching {
            AimobixVpnService.start(this, methodId, smartRouting)
        }.onFailure { t ->
            VpnStateBus.setError(t.message ?: t::class.java.simpleName)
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
