import pathlib
import subprocess
import tempfile
import unittest


class DomesticRoutingTest(unittest.TestCase):
    def test_native_routing_and_config_reset(self):
        root = pathlib.Path(__file__).resolve().parents[1]
        hev = root / 'hev-socks5-tunnel'
        includes = ['src', 'src/misc', 'src/core/include', 'third-part/yaml/include',
                    'third-part/lwip/src/include', 'third-part/lwip/src/ports/include',
                    'third-part/hev-task-system/include']
        flags = ['-I' + path for path in includes] + ['-DENABLE_LIBRARY']
        with tempfile.TemporaryDirectory() as temp:
            binary = pathlib.Path(temp) / 'relay-route'
            subprocess.run(['cc', *flags, '-fsyntax-only', 'src/hev-socks5-session.c',
                            'src/hev-socks5-session-tcp.c', 'src/hev-socks5-session-udp.c'],
                           cwd=hev, check=True)
            subprocess.run(['cc', *flags, '-DYAML_VERSION_MAJOR=0', '-DYAML_VERSION_MINOR=2',
                            '-DYAML_VERSION_PATCH=5', '-DYAML_VERSION_STRING="0.2.5"',
                            'src/hev-config.c', *sorted(hev.glob('third-part/yaml/src/*.c')),
                            root / 'tests/relay_route.c', '-o', binary], cwd=hev, check=True)
            subprocess.run([binary], check=True, cwd=temp)
