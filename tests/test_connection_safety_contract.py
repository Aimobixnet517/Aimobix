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

    def test_failover_preserves_explicit_dns_and_ignores_intercepted_probe(self):
        source = (ROOT / 'app/src/main/java/io/aimobix/vpn/engine/core/DnsFailoverManager.kt').read_text()
        self.assertIn('currentCfg.mode != DnsMode.AUTO', source)
        self.assertIn('currentResult.error?.contains("Fake-IP"', source)

    def test_mozilla_does_not_claim_custom_dns_for_device_traffic(self):
        source = (ROOT / 'app/src/mozillaCore/java/io/aimobix/vpn/mozilla/MozillaEngine.kt').read_text()
        self.assertIn('supportsCustomIpDns = false', source)

    def test_slow_link_does_not_rotate_lantern_relays(self):
        source = (ROOT / 'app/src/lanternFull/java/io/aimobix/vpn/engine/lantern/RealLanternBridge.kt').read_text()
        callback = source.split('onSlowThroughput = {', 1)[1].split('},', 1)[0]
        self.assertNotIn('autoOptimize', callback)
        self.assertNotIn('restartVPN', callback)

    def test_dns_failover_rechecks_connection_generation_and_policy(self):
        service = (ROOT / 'app/src/main/java/io/aimobix/vpn/service/AimobixVpnService.kt').read_text()
        manager = (ROOT / 'app/src/main/java/io/aimobix/vpn/engine/core/DnsFailoverManager.kt').read_text()
        self.assertIn('shouldContinue = {', service)
        self.assertIn('startRequestGeneration == generationAtTrigger', service)
        self.assertGreaterEqual(manager.count('abortIfUserChangedDns()'), 3)

    def test_mozilla_does_not_claim_core_resolver_filters_tunnel(self):
        source = (ROOT / 'app/src/mozillaCore/java/io/aimobix/vpn/mozilla/MozillaEngine.kt').read_text()
        self.assertNotIn('AdBlock DNS enabled', source)
        self.assertIn('removeLegacyBlockingDns(context)', source)
        self.assertIn('servers.length() == 1 && servers.optString(0) == BLOCKING_DOH', source)

    def test_each_push_creates_distinct_draft_without_deleting_release(self):
        workflow = (ROOT / '.github/workflows/ci-build.yml').read_text()
        self.assertIn('TAG="v1.0.0-draft-${Vc}"', workflow)
        self.assertNotIn('gh release delete "${TAG}"', workflow)


if __name__ == '__main__':
    unittest.main()
