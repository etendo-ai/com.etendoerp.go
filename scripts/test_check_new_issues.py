# @covers scripts/check-new-issues.py
"""Unit tests for scripts/check-new-issues.py.

Run from the module root:  python3 -m unittest discover -s scripts
"""
import argparse
import importlib.util
import io
import os
import types
import unittest

_SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'check-new-issues.py')
_spec = importlib.util.spec_from_file_location('check_new_issues', _SCRIPT)
check = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(check)


def issue(rule='java:S107', path='src/A.java', content='h1', line=41):
    return {'key': f'{rule}-{line}', 'rule': rule, 'component': f'pk:{path}', 'hash': content, 'line': line,
            'severity': 'MAJOR', 'message': 'Constructor has 8 parameters'}


class FakeSonar:
    def __init__(self, branches, error=None):
        self.branches, self.error = branches, error

    def get(self, _path, **params):
        if self.error:
            raise self.error
        assert params['componentKeys'] == 'pk'
        found = [i for i in self.branches[params['branch']]
                 if not (params.get('resolved') == 'false' and i.get('closed'))]
        start = (params['p'] - 1) * params['ps']
        return {'issues': found[start:start + params['ps']], 'total': len(found)}


def run(current, base, files=None, error=None):
    out = io.StringIO()
    args = argparse.Namespace(branch='pr', base_branch='develop', project_key='pk', report_task='', wait_timeout=1)
    files = {'src/A.java': 'src/A.java'} if files is None else files
    code = check.run(args, {'SONAR_HOST_URL': 'https://s/'}, FakeSonar({'pr': current, 'develop': base}, error), out, files)
    return code, out.getvalue()


class CheckNewIssuesTest(unittest.TestCase):
    def test_an_issue_on_an_unchanged_line_fails(self):
        code, text = run([issue()], [])
        self.assertEqual(code, 1)
        self.assertIn('src/A.java:41', text)

    def test_an_issue_the_base_has_passes_even_if_it_moved(self):
        self.assertEqual(run([issue(line=90)], [issue(line=41)])[0], 0)

    def test_an_issue_the_base_already_fixed_passes(self):
        self.assertEqual(run([issue()], [{**issue(), 'closed': True}])[0], 0)

    def test_a_second_identical_issue_is_new(self):
        code, text = run([issue(), issue(line=60)], [issue()])
        self.assertEqual((code, '1 new' in text), (1, True))

    def test_other_files_are_ignored(self):
        self.assertEqual(run([issue(path='src/Other.java')], [])[0], 0)

    def test_a_renamed_file_keeps_its_issues(self):
        self.assertEqual(run([issue(path='src/B.java')], [issue()], {'src/B.java': 'src/A.java'})[0], 0)

    def test_more_than_a_page(self):
        many = [issue(content=f'h{n}', line=n) for n in range(check.PAGE + 1)]
        self.assertEqual(run(many, many)[0], 0)

    def test_unreadable_sonar_fails(self):
        self.assertEqual(run([], [], error=check.gate.SonarError('down'))[0], 1)

    def test_changed_files(self):
        output = 'M\0src/A.java\0R090\0src/Old.java\0src/New.java\0D\0src/Gone.java\0A\0src/B.java\0'
        files = check.changed_files('origin/develop', lambda *a, **k: types.SimpleNamespace(stdout=output))
        self.assertEqual(files, {'src/A.java': 'src/A.java', 'src/New.java': 'src/Old.java', 'src/B.java': 'src/B.java'})


if __name__ == '__main__':
    unittest.main()
