# @covers scripts/redact-ci-logs.py
"""Unit tests for scripts/redact-ci-logs.py (the same file lives in etendo_schema_forge/scripts).

Run from the module root:  python3 -m unittest discover -s scripts
"""

import contextlib
import gzip
import importlib.util
import io
import os
import tempfile
import unittest

_SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'redact-ci-logs.py')
_spec = importlib.util.spec_from_file_location('redact_ci_logs', _SCRIPT)
redact = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(redact)


class RedactCiLogsTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp(prefix='redact-')

    def tearDown(self):
        for root, _dirs, names in os.walk(self.dir, topdown=False):
            for name in names:
                os.remove(os.path.join(root, name))
            os.rmdir(root)

    def write(self, name, data):
        path = os.path.join(self.dir, name)
        with open(path, 'wb') as handle:
            handle.write(data)
        return path

    def run_main(self, environ):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            status = redact.main([self.dir], environ)
        return status, out.getvalue()

    def test_redacts_plain_and_encoded_forms_without_printing_them(self):
        path = self.write('tomcat.log', b'pw=p&ss<word1 html=p&amp;ss&lt;word1 url=p%26ss%3Cword1\n')
        status, out = self.run_main({'REDACT_PASSWORD': 'p&ss<word1', 'OTHER': 'p&ss<word1'})
        self.assertEqual(status, 0)
        with open(path, 'rb') as handle:
            self.assertEqual(handle.read(), b'pw=[REDACTED] html=[REDACTED] url=[REDACTED]\n')
        self.assertNotIn('word1', out)
        self.assertIn('Redacted 3 occurrence(s)', out)

    def test_redacts_inside_a_gz_file(self):
        path = self.write('openbravo-1.log.gz', gzip.compress(b'token ghp_secret123 here\n'))
        status, _out = self.run_main({'REDACT_TOKEN': 'ghp_secret123'})
        self.assertEqual(status, 0)
        with open(path, 'rb') as handle:
            self.assertEqual(gzip.decompress(handle.read()), b'token [REDACTED] here\n')

    def test_skips_a_short_value_with_a_warning_naming_only_the_variable(self):
        path = self.write('a.log', b'user abc logged in\n')
        status, out = self.run_main({'REDACT_SHORT': 'abc'})
        self.assertEqual(status, 0)
        with open(path, 'rb') as handle:
            self.assertEqual(handle.read(), b'user abc logged in\n')
        self.assertIn('REDACT_SHORT', out)
        self.assertNotIn('abc', out)

    def test_empties_a_corrupt_gz_instead_of_leaving_it(self):
        path = self.write('openbravo-2.log.gz', b'not gzip, secret-value inside')
        status, out = self.run_main({'REDACT_X': 'secret-value'})
        self.assertEqual(status, 0)
        with open(path, 'rb') as handle:
            content = gzip.decompress(handle.read())
        self.assertNotIn(b'secret-value', content)
        self.assertIn(b'could not be redacted', content)
        self.assertIn('its content was removed', out)

    def test_redacts_a_multi_line_value_whole_and_line_by_line(self):
        key = '-----BEGIN KEY-----\nAAAAB3NzaC1yc2EAAAADAQAB\nok\n-----END KEY-----'
        path = self.write('env.log', (f'full:\n{key}\nalone: AAAAB3NzaC1yc2EAAAADAQAB\n').encode())
        status, out = self.run_main({'REDACT_SSH_KEY': key})
        self.assertEqual(status, 0)
        with open(path, 'rb') as handle:
            content = handle.read()
        self.assertNotIn(b'AAAAB3NzaC1yc2EAAAADAQAB', content)
        self.assertNotIn(b'BEGIN KEY', content)
        self.assertIn('REDACT_SSH_KEY', out)  # the 2-character line "ok" is reported as skipped

    def test_returns_1_when_a_file_can_be_neither_redacted_nor_removed(self):
        self.write('a.log', b'secret-value')
        original = redact.redact_file, redact.neutralize
        try:
            redact.redact_file = lambda *_: (_ for _ in ()).throw(OSError('disk'))
            redact.neutralize = lambda _file: False
            status, out = self.run_main({'REDACT_X': 'secret-value'})
        finally:
            redact.redact_file, redact.neutralize = original
        self.assertEqual(status, 1)
        self.assertIn('::error::', out)


if __name__ == '__main__':
    unittest.main()
