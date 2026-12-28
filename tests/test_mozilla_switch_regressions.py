import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]


class MozillaRegressionChecks(unittest.TestCase):
    def test_core_start_is_serialized_and_settings_use_put(self):
        source = (ROOT / 'app/src/mozillaCore/java/io/aimobix/vpn/mozilla/MozillaEngine.kt').read_text()
        self.assertIn('@Synchronized\n    private fun ensureCore', source)
        self.assertIn('.put(putBody.toRequestBody(', source)
        self.assertIn('if (tunUp) ConnectTrace.record', source)
        self.assertIn('if (s.transport == "auto") "h2"', source)
        self.assertIn('tag == "fastest" || tag == "auto" || tag.isBlank()) ""', source)

    def test_switch_requests_new_method_and_displays_old_method(self):
        root = (ROOT / 'app/src/main/java/io/aimobix/vpn/ui/AimobixRoot.kt').read_text()
        home = (ROOT / 'app/src/main/java/io/aimobix/vpn/ui/screens/HomeScreen.kt').read_text()
        self.assertIn('vpnState.activeMethodId != settings.selectedMethodId', root)
        self.assertIn('onRequestConnect(settings.selectedMethodId, settings.smartRouting)', root)
        self.assertIn('if (otherActiveMethodName != null) ConnectionPhase.DISCONNECTED', home)

    def test_cold_start_does_not_stop_phantom_lantern(self):
        service = (ROOT / 'app/src/main/java/io/aimobix/vpn/service/AimobixVpnService.kt').read_text()
        bridge = (ROOT / 'app/src/lanternFull/java/io/aimobix/vpn/engine/lantern/RealLanternBridge.kt').read_text()
        self.assertIn('private var ownedMethodId: String? = null', service)
        self.assertIn('previousMethod != null && previousMethod != methodId', service)
        self.assertIn('preferencesStore.reloadFromDisk().selectedMethodId', service)
        self.assertIn('val wasRunningNative = nativeReady && hadVpn', bridge)
        self.assertIn('Mobile.stopVPN()', bridge.split('if (wasRunningNative) {', 1)[1].split('.onFailure', 1)[0])


if __name__ == '__main__':
    unittest.main()
