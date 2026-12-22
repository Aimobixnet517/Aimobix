import importlib.util
import pathlib
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("tor_native_extract", ROOT / "scripts/extract-tor-native.py")
EXTRACTOR = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(EXTRACTOR)


class TorNativeExtractionTest(unittest.TestCase):
    def test_mismatched_artifact_fails_without_creating_output(self):
        with tempfile.TemporaryDirectory() as folder:
            directory = pathlib.Path(folder)
            aar = directory / "wrong.aar"
            aar.write_bytes(b"not the pinned tor artifact")
            target = directory / "out"
            with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
                EXTRACTOR.extract(aar, target)
            self.assertFalse(target.exists())

    def test_both_supported_apk_architectures_are_pinned(self):
        self.assertEqual(set(EXTRACTOR.ABIS), {"arm64-v8a", "armeabi-v7a"})
        self.assertEqual(len(EXTRACTOR.TOR_AAR_SHA256), 64)


if __name__ == "__main__":
    unittest.main()
