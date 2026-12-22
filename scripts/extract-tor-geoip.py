#!/usr/bin/env python3
"""Extract the matching official GeoIP databases from the pinned Tor AAR."""
import sys
import hashlib
import zipfile
from pathlib import Path
TOR_AAR_SHA256 = "85083f2e4dcffdda46849b10cda81cbfaf7e484fb0fad3c23b91ee5f7c9ab061"

source, destination = map(Path, sys.argv[1:])
if hashlib.sha256(source.read_bytes()).hexdigest() != TOR_AAR_SHA256:
    raise ValueError('Tor AAR checksum mismatch')
destination.mkdir(parents=True, exist_ok=False)
with zipfile.ZipFile(source) as archive:
    for name in ('geoip', 'geoip6'):
        info = archive.getinfo('res/raw/' + name)
        if not 1000 < info.file_size < 32 * 1024 * 1024:
            raise ValueError('Unexpected Tor GeoIP size')
        (destination / name).write_bytes(archive.read(info))
