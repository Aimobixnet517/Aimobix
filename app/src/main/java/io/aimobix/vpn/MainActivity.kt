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
import io.aimobix.vpn.ui.AimobixRoot
import io.aimobix.vpn.ui.theme.AimobixTheme

class MainActivity : ComponentActivity() {

    private var pendingMethodId: String? = null
    private var pendingSmartRouting: Boolean = true

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val method = pendingMethodId ?: return@registerForActivityResult
            AimobixVpnService.start(this, method, pendingSmartRouting)
        }
        pendingMethodId = null
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Foreground VPN works cleanly even if user skips notification banner. */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        val app = application as AimobixApp

        setContent {
            AimobixTheme {
                AimobixRoot(
                    preferencesStore = app.preferencesStore,
                    publicIpService = app.publicIpService,
                    engineUpdateRepository = app.engineUpdateRepository,
                    onRequestConnect = { methodId, smartRouting ->
                        val prepareIntent = VpnService.prepare(this)
                        if (prepareIntent != null) {
                            pendingMethodId = methodId
                            pendingSmartRouting = smartRouting
                            vpnPermissionLauncher.launch(prepareIntent)
                        } else {
                            AimobixVpnService.start(this, methodId, smartRouting)
                        }
                    },
                    onRequestDisconnect = {
                        AimobixVpnService.stop(this)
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
}
