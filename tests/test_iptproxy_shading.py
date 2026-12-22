"""Safety checks for the standalone PT JNI relocator; no Android build needed."""
import pathlib
import subprocess
import tempfile
import unittest
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "scripts/shade-iptproxy-aar.py"


class IptproxyShadingTests(unittest.TestCase):
    def test_bad_aar_cannot_overwrite_existing_output(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            source, output = root / "bad.aar", root / "out.aar"
            with zipfile.ZipFile(source, "w") as aar:
                aar.writestr("classes.jar", b"not a jar")
            output.write_bytes(b"last good artifact")
            result = subprocess.run(["python3", str(SCRIPT), str(source), str(output)], capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(output.read_bytes(), b"last good artifact")
            self.assertFalse((root / "out.aar.tmp").exists())

    def test_rejects_zip_slip(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            source, output = root / "bad.aar", root / "out.aar"
            with zipfile.ZipFile(source, "w") as aar:
                aar.writestr("../../escape", b"bad")
            result = subprocess.run(["python3", str(SCRIPT), str(source), str(output)], capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(b"unsafe AAR entry", result.stdout)
            self.assertFalse(output.exists())

    def test_same_path_rejected(self):
        result = subprocess.run(["python3", str(SCRIPT), "/tmp/a.aar", "/tmp/a.aar"], capture_output=True)
        self.assertNotEqual(result.returncode, 0)


if __name__ == "__main__":
    unittest.main()
