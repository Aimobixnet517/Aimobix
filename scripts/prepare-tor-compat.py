#!/usr/bin/env python3
"""Stage pinned upstream TorService sources for compiling with the app's Java toolchain.

This stages source only; it does not compile or register a Tor engine. The JNI
binary is taken separately from the pinned 0.4.9.18.1 AAR. Upstream's Java
FileObserver fix (a51d7e7) is used because the 0.4.9.18.1 version crashes on
Android 24-28. Control classes are identical to the 0.4.9.18.1 release.
"""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

SOURCE_COMMIT = "a51d7e7ef9835258050644d33d27bcc7ccd34f21"
BINARY_VERSION = "0.4.9.18.1"
ROOT = "tor-android-binary/src/main/java/"
CONTROL = (
    "Bytes.java", "ConfigEntry.java", "EventHandler.java", "EventListener.java",
    "PasswordDigest.java", "RawEventListener.java", "TorControlCommands.java",
    "TorControlConnection.java", "TorControlError.java", "TorControlSyntaxError.java",
)


def read_blob(repo: Path, name: str) -> bytes:
    return subprocess.check_output(
        ["git", "-C", str(repo), "show", f"{SOURCE_COMMIT}:{name}"],
        stderr=subprocess.PIPE,
    )


def stage_source(repo: Path, output: Path) -> None:
    if output.exists():
        raise FileExistsError("Output already exists; refusing to replace it")
    output.parent.mkdir(parents=True, exist_ok=True)
    stage = Path(tempfile.mkdtemp(prefix=".tor-source-", dir=output.parent))
    try:
        service_path = "org/torproject/jni/TorService.java"
        service = read_blob(repo, ROOT + service_path)
        old = b"public static final String VERSION_NAME = BuildConfig.VERSION_NAME;"
        if service.count(old) != 1:
            raise ValueError("Unexpected upstream TorService source")
        # This source is compiled in the app namespace rather than the upstream
        # AAR namespace, so the AAR's generated BuildConfig is not available.
        service = service.replace(old, f'public static final String VERSION_NAME = "{BINARY_VERSION}";'.encode())
        # onDestroy only requests shutdown and broadcasts OFF early. The host
        # must wait for the native thread to exit before releasing VPN ownership.
        anchor = b"    public int getSocksPort() {"
        if service.count(anchor) != 1:
            raise ValueError("Unexpected upstream Tor shutdown contract")
        service = service.replace(anchor, b"    public void awaitNativeExit() throws InterruptedException { torThread.join(); }\n\n" + anchor)
        entries = {service_path: service}
        for name in CONTROL:
            path = "net/freehaven/tor/control/" + name
            entries[path] = read_blob(repo, ROOT + path)
        for path, content in entries.items():
            target = stage / "java" / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(content)
        (stage / "LICENSE").write_bytes(read_blob(repo, "LICENSE"))
        (stage / "AndroidManifest.xml").write_text(
            '<manifest xmlns:android="http://schemas.android.com/apk/res/android">\n'
            '    <application>\n'
            '        <service android:name="org.torproject.jni.TorService" android:exported="false" />\n'
            '    </application>\n'
            '</manifest>\n', encoding="utf-8")
        os.rename(stage, output)
    finally:
        if stage.exists():
            shutil.rmtree(stage)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repository", type=Path, help="checkout containing the pinned upstream commit")
    parser.add_argument("output", type=Path, help="new source-staging directory")
    args = parser.parse_args()
    stage_source(args.repository, args.output)


if __name__ == "__main__":
    main()
