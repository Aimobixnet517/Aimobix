import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]


class ConnectionSafetyContractTests(unittest.TestCase):
    def test_mozilla_direct_route_is_not_used_for_vpn_ping(self):
        service = (ROOT / 'app/src/main/java/io/aimobix/vpn/service/AimobixVpnService.kt').read_text()
        telemetry = (ROOT / 'app/src/main/java/io/aimobix/vpn/service/LiveTelemetryTracker.kt').read_text()
        self.assertIn('probeAppRoute = methodId != MozillaEngine.ID', service)
        self.assertIn('if (probeAppRoute && (tick == 1', telemetry)

    def test_ip_lookup_fails_closed_without_vpn_route(self):
        source = (ROOT / 'app/src/main/java/io/aimobix/vpn/data/PublicIpService.kt').read_text()
        root = (ROOT / 'app/src/main/java/io/aimobix/vpn/ui/AimobixRoot.kt').read_text()
        self.assertIn('if (requireVpn) null else RouteClient(client, null)', source)
        self.assertIn('requireVpn = vpnState.phase == ConnectionPhase.CONNECTED', root)

    def test_stop_does_not_pretend_native_cleanup_can_be_preempted(self):
        source = (ROOT / 'app/src/main/java/io/aimobix/vpn/service/AimobixVpnService.kt').read_text()
        self.assertIn('userStopInProgress.compareAndSet(false, true)', source)
        self.assertIn('VPN is still stopping; wait for cleanup before reconnecting', source)

    def test_each_push_creates_distinct_draft_without_deleting_release(self):
        workflow = (ROOT / '.github/workflows/ci-build.yml').read_text()
        self.assertIn('TAG="v1.0.0-draft-${Vc}"', workflow)
        self.assertNotIn('gh release delete "${TAG}"', workflow)


if __name__ == '__main__':
    unittest.main()
