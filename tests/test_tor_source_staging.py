import importlib.util
import pathlib
import tempfile
import unittest
from unittest.mock import patch

ROOT = pathlib.Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("tor_source_staging", ROOT / "scripts/prepare-tor-compat.py")
STAGING = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(STAGING)


class TorSourceStagingTests(unittest.TestCase):
    def test_stages_only_named_blobs_and_private_service(self):
        def fake_blob(repo, path):
            if path.endswith("TorService.java"):
                return b"public static final String VERSION_NAME = BuildConfig.VERSION_NAME;\n    public int getSocksPort() {"
            return b"upstream content"

        with tempfile.TemporaryDirectory() as directory, patch.object(STAGING, "read_blob", side_effect=fake_blob):
            target = pathlib.Path(directory) / "output"
            STAGING.stage_source(pathlib.Path(directory), target)
            service = (target / "java/org/torproject/jni/TorService.java").read_text()
            self.assertIn('VERSION_NAME = "0.4.9.18.1"', service)
            self.assertIn('android:exported="false"', (target / "AndroidManifest.xml").read_text())
            self.assertEqual(len(list((target / "java").rglob("*.java"))), 11)
            self.assertTrue((target / "LICENSE").is_file())

    def test_unexpected_upstream_source_leaves_no_output(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(STAGING, "read_blob", return_value=b"changed"):
            target = pathlib.Path(directory) / "output"
            with self.assertRaisesRegex(ValueError, "Unexpected upstream"):
                STAGING.stage_source(pathlib.Path(directory), target)
            self.assertFalse(target.exists())
            self.assertEqual(list(pathlib.Path(directory).iterdir()), [])


if __name__ == "__main__":
    unittest.main()
