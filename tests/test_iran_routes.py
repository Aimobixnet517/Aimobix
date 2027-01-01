import ipaddress as ip
from pathlib import Path
import unittest


class IranRoutingTest(unittest.TestCase):
    def routes(self, mode, version):
        root = Path(__file__).resolve().parents[1] / "app/src/main/assets/routes"
        return [ip.ip_network(line) for line in (root / f"{mode}{version}.txt").read_text().splitlines()]

    def test_compact_routes_only_exclude_registered_ranges(self):
        for version, prefix, catchall in [(4, 20, "0.0.0.0/0"), (6, 26, "::/0")]:
            allowed = self.routes("allow", version)
            direct = [r for r in self.routes("exclude", version) if r.prefixlen <= prefix]
            partition = direct + allowed
            self.assertEqual(list(ip.collapse_addresses(partition)), [ip.ip_network(catchall)])
            self.assertEqual(sum(r.num_addresses for r in partition), ip.ip_network(catchall).num_addresses)
            self.assertTrue(direct)

    def test_keep_dns_and_mapped_addresses_tunneled(self):
        for mode in ("allow", "public"):
            routes = self.routes(mode, 4)
            for address in ("1.1.1.1", "8.8.8.8", "10.2.0.1", "198.18.0.1"):
                self.assertTrue(any(ip.ip_address(address) in r for r in routes))
            self.assertFalse(any(ip.ip_address("5.112.0.1") in r for r in routes))
