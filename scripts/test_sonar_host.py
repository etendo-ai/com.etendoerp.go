# @covers run-sonar.sh check-sonar-issues.sh
"""Tests for the old-server check of run-sonar.sh and check-sonar-issues.sh.

Run from the module root:  python3 -m unittest discover -s scripts
"""

import os
import subprocess
import tempfile
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OLD_HOSTS = ('https://sonar.etendo.cloud', 'https://sonar.etendo.cloud/', 'http://sonar.etendo.cloud')
OTHER_HOSTS = ('https://sonar1.etendo.cloud', 'https://sonar.example.com')
MISSING_REF = 'no-such-ref-etp-6877'


class SonarHostTest(unittest.TestCase):

    def run_script(self, host, *command):
        """Runs the script with a sonar-scanner stub that always fails, so nothing is analyzed."""
        with tempfile.TemporaryDirectory(prefix='sonar-host-') as bin_dir:
            stub = os.path.join(bin_dir, 'sonar-scanner')
            with open(stub, 'w', encoding='utf-8') as out:
                out.write('#!/usr/bin/env bash\necho "SCANNER RAN"\nexit 1\n')
            os.chmod(stub, 0o755)
            env = dict(os.environ, SONAR_HOST_URL=host, SONAR_TOKEN='unused',
                       PATH=bin_dir + os.pathsep + os.environ['PATH'])
            result = subprocess.run(['bash', *command], cwd=ROOT, env=env, text=True, check=False,
                                    stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT)
        return result.returncode, result.stdout

    def assert_stopped(self, code, output):
        self.assertEqual(code, 1, output)
        self.assertIn('points to the old Sonar server', output)
        self.assertIn('SONAR_HOST_URL=https://sonar1.etendo.cloud', output)

    def test_run_sonar_stops_on_the_old_server(self):
        for host in OLD_HOSTS:
            with self.subTest(host=host):
                code, output = self.run_script(host, 'run-sonar.sh', '--base-ref', MISSING_REF)
                self.assert_stopped(code, output)
                self.assertNotIn('Base commit/ref not found', output)

    def test_run_sonar_goes_on_with_any_other_server(self):
        for host in OTHER_HOSTS:
            with self.subTest(host=host):
                _, output = self.run_script(host, 'run-sonar.sh', '--base-ref', MISSING_REF)
                self.assertNotIn('old Sonar server', output)
                self.assertIn('Base commit/ref not found: ' + MISSING_REF, output)

    def test_check_sonar_issues_stops_on_the_old_server(self):
        for host in OLD_HOSTS:
            with self.subTest(host=host):
                code, output = self.run_script(host, 'check-sonar-issues.sh', 'HEAD')
                self.assert_stopped(code, output)
                self.assertNotIn('SCANNER RAN', output)

    def test_check_sonar_issues_goes_on_with_any_other_server(self):
        for host in OTHER_HOSTS:
            with self.subTest(host=host):
                code, output = self.run_script(host, 'check-sonar-issues.sh', 'HEAD')
                self.assertEqual(code, 0, output)
                self.assertNotIn('old Sonar server', output)
                self.assertIn('SCANNER RAN', output)


if __name__ == '__main__':
    unittest.main()
