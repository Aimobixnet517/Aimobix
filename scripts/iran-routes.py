"""Generate exact Iran exclusions and bounded legacy allowed routes from RIPE NCC delegated data.
Usage: python3 scripts/iran-routes.py delegated-ripencc-latest
Source: https://ftp.ripe.net/pub/stats/ripencc/delegated-ripencc-latest
"""
import ipaddress as ip
from pathlib import Path
import sys

out = Path(__file__).resolve().parents[1] / "app/src/main/assets/routes"
out.mkdir(exist_ok=True)
data = Path(sys.argv[1]).read_text().splitlines()
for version in (4, 6):
    blocks = []
    for line in data:
        if not line.startswith(f"ripencc|IR|ipv{version}|"):
            continue
        _, _, _, start, size, _, status, *_ = line.split('|')
        if status not in ('allocated', 'assigned'):
            continue
        if version == 4:
            first = ip.ip_address(start)
            blocks.extend(ip.summarize_address_range(first, first + int(size) - 1))
        else:
            blocks.append(ip.ip_network(start + '/' + size))
    exact = list(ip.collapse_addresses(blocks))
    assert len(exact) > 100
    # Avoid huge Binder transactions on systems without VpnService.excludeRoute.
    # Smaller Iranian blocks stay in the VPN. Never round up into foreign space.
    large = [b for b in exact if b.prefixlen <= (20 if version == 4 else 26)]
    base = ip.IPv4Address if version == 4 else ip.IPv6Address
    cursor = base(0)
    allowed = []
    for block in large:
        if cursor < block.network_address:
            allowed.extend(ip.summarize_address_range(cursor, block.network_address - 1))
        cursor = block.broadcast_address + 1
    allowed.extend(ip.summarize_address_range(cursor, base(2**cursor.max_prefixlen - 1)))
    assert sum(b.num_addresses for b in allowed + large) == 2**cursor.max_prefixlen
    for name, entries in [('exclude', exact), ('allow', allowed)]:
        print(version, name, len(entries))
        (out / f'{name}{version}.txt').write_text(''.join(f'{net}\n' for net in entries))
    # Intersect with the existing Proton LAN exclusions for the allow-LAN option.
    if version == 4:
        import re
        source = (out.parents[1] / 'java/io/aimobix/vpn/engine/proton/ProtonModels.kt').read_text()
        text = source.split('const val NON_LAN_ALLOWED_IPS_V4 =')[1].split('/**')[0]
        public = [ip.ip_network(x) for x in re.findall(r'[0-9.]+/\d+', text)]
    else:
        public = [ip.ip_network('2000::/3')]
    subset = [max(a, b, key=lambda x: x.prefixlen) for a in allowed for b in public if a.overlaps(b)]
    (out / f'public{version}.txt').write_text(''.join(f'{net}\n' for net in ip.collapse_addresses(subset)))
