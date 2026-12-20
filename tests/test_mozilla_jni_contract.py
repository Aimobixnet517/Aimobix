"""Guard the registered native bridge contract without requiring an Android device."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]


class MozillaJniContractTest(unittest.TestCase):
    def test_kotlin_native_methods_match_registered_names_and_descriptors(self):
        kotlin = (ROOT / 'app/src/main/java/io/aimobix/vpn/mozilla/Tun2Socks.kt').read_text()
        native = (ROOT / 'hev-socks5-tunnel/src/hev-jni.c').read_text()
        jni = dict(re.findall(r'\{\s*"(TProxy\w+)",\s*"([^\"]+)"', native))
        types = {'String': 'Ljava/lang/String;', 'Int': 'I', 'Boolean': 'Z', 'LongArray': '[J'}
        declarations = re.findall(
            r'private\s+external\s+fun\s+(TProxy\w+)\(([^)]*)\)\s*:\s*(\w+)', kotlin,
        )
        actual = {}
        for name, args, return_type in declarations:
            parameters = [arg.strip().split(':', 1)[1].strip() for arg in args.split(',') if arg.strip()]
            actual[name] = '(' + ''.join(types[arg] for arg in parameters) + ')' + types[return_type]
        self.assertEqual(len(jni), 4)
        self.assertEqual(actual, jni)
        self.assertIn('TProxyStartService(configPath, tun.fd)', kotlin)

    def test_native_class_name_and_keep_rule_are_consistent(self):
        kotlin = (ROOT / 'app/src/main/java/io/aimobix/vpn/mozilla/Tun2Socks.kt').read_text()
        gradle = (ROOT / 'hev-socks5-tunnel/build.gradle.kts').read_text()
        rules = (ROOT / 'app/proguard-rules.pro').read_text()
        self.assertRegex(kotlin, r'package io\.aimobix\.vpn\.mozilla\b')
        self.assertRegex(kotlin, r'object Tun2Socks\b')
        self.assertIn('-DPKGNAME=io/aimobix/vpn/mozilla', gradle)
        self.assertIn('-DCLSNAME=Tun2Socks', gradle)
        self.assertIn('-keep class io.aimobix.vpn.mozilla.Tun2Socks { *; }', rules)


if __name__ == '__main__':
    unittest.main()
