#!/usr/bin/env python3
"""Extract the official Tor Android native library, without using its Java AAR API.

The official upstream explicitly supports embedding libtor.so directly. This
extractor does NOT make a usable Tor engine: a matching JNI/control adapter,
VPN routing, PTs and runtime testing are still required. The AAR is pinned so a
changed upstream artifact fails closed instead of being silently substituted.
"""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import struct
import tempfile
import zipfile

TOR_VERSION = "0.4.9.18.1"
TOR_AAR_SHA256 = "85083f2e4dcffdda46849b10cda81cbfaf7e484fb0fad3c23b91ee5f7c9ab061"
# ABI, ELF class, little-endian ELF e_machine.
ABIS = {"armeabi-v7a": (1, 40), "arm64-v8a": (2, 183)}
MAX_LIBRARY_BYTES = 32 * 1024 * 1024
REQUIRED_JNI = (
    b"Java_org_torproject_jni_TorService_createTorConfiguration\0",
    b"Java_org_torproject_jni_TorService_mainConfigurationFree\0",
    b"Java_org_torproject_jni_TorService_mainConfigurationSetCommandLine\0",
    b"Java_org_torproject_jni_TorService_mainConfigurationSetupControlSocket\0",
    b"Java_org_torproject_jni_TorService_prepareFileDescriptor\0",
    b"Java_org_torproject_jni_TorService_runMain\0",
)


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as file:
        for chunk in iter(lambda: file.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def extract(aar: Path, output: Path) -> None:
    if sha256_file(aar) != TOR_AAR_SHA256:
        raise ValueError("Tor AAR SHA-256 mismatch")
    if output.exists():
        raise FileExistsError("Output already exists; refusing to replace it")
    output.parent.mkdir(parents=True, exist_ok=True)
    stage = Path(tempfile.mkdtemp(prefix=".tor-native-", dir=output.parent))
    try:
        with zipfile.ZipFile(aar) as archive:
            for abi, (elf_class, machine) in ABIS.items():
                name = f"jni/{abi}/libtor.so"
                infos = [entry for entry in archive.infolist() if entry.filename == name]
                if len(infos) != 1 or infos[0].file_size > MAX_LIBRARY_BYTES:
                    raise ValueError(f"Missing, duplicate or oversized {name}")
                data = archive.read(infos[0])
                if len(data) < 20 or data[:4] != b"\x7fELF" or data[4] != elf_class or data[5] != 1:
                    raise ValueError(f"Unexpected ELF format for {abi}")
                if struct.unpack_from("<H", data, 18)[0] != machine:
                    raise ValueError(f"Unexpected ELF architecture for {abi}")
                if any(symbol not in data for symbol in REQUIRED_JNI):
                    raise ValueError(f"Missing expected TorService JNI symbol for {abi}")
                destination = stage / abi / "libtor.so"
                destination.parent.mkdir()
                destination.write_bytes(data)
        # Same-filesystem rename; no partially extracted ABI set is exposed.
        os.rename(stage, output)
    finally:
        if stage.exists():
            shutil.rmtree(stage)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("aar", type=Path)
    parser.add_argument("output", type=Path, help="new directory for ABI subdirectories")
    args = parser.parse_args()
    extract(args.aar, args.output)


if __name__ == "__main__":
    main()
