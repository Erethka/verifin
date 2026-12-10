import ctypes.util
import subprocess
import sys
import unittest
from pathlib import Path


CONNECT_CHECK = r'''
import ctypes
import errno
import socket
from http.server import HTTPServer, BaseHTTPRequestHandler

seccomp = ctypes.CDLL('libseccomp.so.2', use_errno=True)
seccomp.seccomp_init.argtypes = [ctypes.c_uint32]
seccomp.seccomp_init.restype = ctypes.c_void_p
seccomp.seccomp_syscall_resolve_name.argtypes = [ctypes.c_char_p]
seccomp.seccomp_syscall_resolve_name.restype = ctypes.c_int
seccomp.seccomp_rule_add.argtypes = [ctypes.c_void_p, ctypes.c_uint32, ctypes.c_int, ctypes.c_uint]
seccomp.seccomp_rule_add.restype = ctypes.c_int
seccomp.seccomp_load.argtypes = [ctypes.c_void_p]
seccomp.seccomp_load.restype = ctypes.c_int
context = seccomp.seccomp_init(0x7fff0000)
assert context
connect_call = seccomp.seccomp_syscall_resolve_name(b'connect')
assert connect_call >= 0
assert seccomp.seccomp_rule_add(context, 0x00050000 | errno.EPERM, connect_call, 0) == 0
assert seccomp.seccomp_load(context) == 0
server = HTTPServer(('127.0.0.1', 0), BaseHTTPRequestHandler)
server.server_close()
try:
    socket.create_connection(('127.0.0.1', 9), timeout=2)
except OSError as error:
    assert error.errno == errno.EPERM
else:
    raise AssertionError('Outbound connect unexpectedly allowed')
'''


class SecurityTests(unittest.TestCase):
    @unittest.skipUnless(sys.platform == 'linux' and ctypes.util.find_library('seccomp'),
                         'Linux libseccomp is required')
    def test_denied_connect_returns_permission_error_and_allows_http_startup(self):
        unit = Path(__file__).with_name('verifin-sync.service').read_text()
        self.assertIn('SystemCallFilter=~connect\n', unit)
        self.assertIn('SystemCallErrorNumber=EPERM\n', unit)
        result = subprocess.run([sys.executable, '-I', '-c', CONNECT_CHECK],
                                capture_output=True, text=True, timeout=15)
        self.assertEqual(result.returncode, 0, result.stderr)


if __name__ == '__main__':
    unittest.main()
