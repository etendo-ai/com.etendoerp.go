# @covers .githooks/lib/git-conventions.sh
# @covers scripts/check-git-conventions.sh
"""Unit tests for .githooks/lib/git-conventions.sh, the conventions the hooks and the git-conventions
job of PR Guards check, and for scripts/check-git-conventions.sh, that job's script.

Run from the module root:  python3 -m unittest discover -s scripts
"""

import os
import shutil
import subprocess
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
LIB = os.path.join(HERE, '..', '.githooks', 'lib', 'git-conventions.sh')
CHECK = os.path.join(HERE, 'check-git-conventions.sh')


def bash(script, *args):
    result = subprocess.run(['bash', '-c', '. "$0"; ' + script, LIB, *args],
                            capture_output=True, text=True, check=True)
    return result.stdout.strip()


def message_problem(message):
    with tempfile.NamedTemporaryFile('w', suffix='.msg', delete=False) as handle:
        handle.write(message)
    try:
        return bash('commit_message_problem "$1"', handle.name)
    finally:
        os.unlink(handle.name)


class CommitMessageTest(unittest.TestCase):

    def test_accepts_the_feature_epic_and_hotfix_prefixes(self):
        for subject in ('Feature ETP-5695: Run goTestUnit in the pre-push',
                        'Epic ETP-3504: Merge develop',
                        'Hotfix ETP-12: Fix the totals',
                        'Feature ETP-5695: Warm the cache\n\nA body that explains why.\n'):
            self.assertEqual(message_problem(subject), '', subject)

    def test_an_issue_commit_needs_the_jira_key_in_the_body(self):
        self.assertEqual(message_problem('Issue #42: Fix NPE on session expiry\n\nETP-3400\n'), '')
        self.assertIn('Jira key', message_problem('Issue #42: Fix NPE on session expiry\n'))
        self.assertIn('Jira key', message_problem('Issue #42: Fix ETP-3400 typo\n\nNo key here.\n'))

    def test_rejects_other_prefixes_and_a_missing_ticket(self):
        for subject in ('Fix the totals', 'feature ETP-1: lower case', 'Feature: no ticket',
                        'Feature ETP-12345: five digits', 'Feature ETP-1:no space'):
            self.assertIn('must start with', message_problem(subject), subject)

    def test_counts_the_first_line_against_the_80_character_limit(self):
        subject = 'Feature ETP-5695: ' + 'x' * 62
        self.assertEqual(len(subject), 80)
        self.assertEqual(message_problem(subject), '')
        self.assertIn('81 characters', message_problem(subject + 'y'))

    def test_skips_comments_and_messages_git_writes_itself(self):
        self.assertEqual(message_problem('# Please enter the commit message\n\nFeature ETP-1: Do it\n'), '')
        for subject in ("Merge remote-tracking branch 'origin/develop' into feature/ETP-5695",
                        'fixup! Feature ETP-1: Do it', 'squash! Feature ETP-1: Do it'):
            self.assertEqual(message_problem(subject), '', subject)


class BranchTest(unittest.TestCase):

    def problem(self, branch, target):
        return bash('branch_problem "$1" "$2"', branch, target)

    def test_accepts_the_conventional_names(self):
        for branch, target in (('feature/ETP-5695', 'develop'), ('feature/ETP-3400-Y26', 'develop'),
                               ('epic/ETP-3504', 'develop'), ('hotfix/#42-ETP-3400', 'main'),
                               ('hotfix/ETP-3400', 'develop'), ('mergeblock/ETP-5717', 'main'),
                               ('mergeblock/auto-20261204-1600', 'main'), ('mergeblock/manual-20261204-0900', 'main'),
                               ('develop', 'develop'), ('main', 'develop')):
            self.assertEqual(self.problem(branch, target), '', branch)

    def test_blocks_a_branch_that_main_does_not_accept(self):
        for branch in ('feature/ETP-5695', 'epic/ETP-3504', 'develop'):
            self.assertIn('cannot target main', self.problem(branch, 'main'), branch)

    def test_blocks_an_unusual_name(self):
        for branch in ('chore/bump-core', 'feature/etp-5695', 'feature/ETP-5695-extra'):
            self.assertIn('is not feature/ETP-1234', self.problem(branch, 'develop'), branch)


class PrTitleTest(unittest.TestCase):

    def problem(self, title):
        return bash('pr_title_problem "$1"', title)

    def test_accepts_the_commit_prefixes(self):
        for title in ('Feature ETP-6619: Check the PR conventions in PR Guards',
                      'Epic ETP-6546: Consolidate CSP origins', 'Hotfix ETP-12: Fix the totals',
                      'Issue #42: Fix NPE on session expiry',
                      'Feature ETP-6516: Support the Remesas redesign with empty defaults and line refresh'):
            self.assertEqual(self.problem(title), '', title)

    def test_rejects_other_prefixes(self):
        for title in ('Mergeblock 04/12 16:08 (auto)', 'Fix the totals', 'Feature ETP-1:no space', ''):
            self.assertIn('must start with', self.problem(title), title)

    def test_rejects_the_characters_git_police_banned(self):
        for char in ('"', "'", '`', '$', '\\', '\t', '°', '©', '®', '¿', '¡', '•'):
            title = 'Feature ETP-6040: Assign the cut' + char + 's owner'
            self.assertIn('not allowed in a PR title', self.problem(title), repr(char))


def isolated_env():
    """The environment without GIT_* variables: a hook run from a linked worktree exports GIT_DIR, and
    git in the throwaway repository would then write to the real one (as in test_post_rewrite.py)."""
    return {key: value for key, value in os.environ.items() if not key.startswith('GIT_')}


class CheckScriptTest(unittest.TestCase):
    """Runs scripts/check-git-conventions.sh against a throwaway repository."""

    def setUp(self):
        self.repo = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.repo)
        self.git('init', '-q', '-b', 'develop')
        self.commit('Feature ETP-1: Start the history')
        self.git('switch', '-q', '-c', 'feature/ETP-6619')

    def git(self, *args):
        return subprocess.run(['git', '-c', 'user.name=t', '-c', 'user.email=t@t', *args], cwd=self.repo,
                              env=isolated_env(), capture_output=True, text=True, check=True).stdout.strip()

    def commit(self, message):
        self.git('commit', '-q', '--allow-empty', '-m', message)

    def run_check(self, branch='feature/ETP-6619', target='develop', title='Feature ETP-6619: Check it'):
        result = subprocess.run(['bash', CHECK, 'develop', 'HEAD', branch, target, title], cwd=self.repo,
                                env=isolated_env(), capture_output=True, text=True)
        return result.returncode, result.stdout

    def test_passes_a_conventional_pr(self):
        self.commit('Feature ETP-6619: Add the check')
        self.commit('Issue #42: Fix the check\n\nETP-6619')
        code, out = self.run_check()
        self.assertEqual(code, 0, out)
        self.assertIn('Commits checked: 2', out)

    def test_fails_on_a_bad_commit_title_or_branch(self):
        self.commit('fix the check')
        code, out = self.run_check(branch='chore/check', title="Feature ETP-6619: The check's title")
        self.assertEqual(code, 1, out)
        self.assertEqual(out.count('::error::'), 3, out)

    def test_skips_real_merge_commits_but_not_a_commit_titled_merge(self):
        self.git('switch', '-q', 'develop')
        self.commit('Feature ETP-2: Move develop ahead')
        self.git('switch', '-q', 'feature/ETP-6619')
        self.git('merge', '-q', '--no-ff', '-m', "Merge branch 'develop' into feature/ETP-6619", 'develop')
        self.commit('Feature ETP-6619: Mention the Auto-Mergeblock job')
        code, out = self.run_check()
        self.assertEqual(code, 0, out)
        self.commit('Merge the two scripts')
        self.commit('fixup! Feature ETP-6619: Mention the job')
        code, out = self.run_check()
        self.assertEqual(code, 1, out)
        self.assertEqual(out.count('did not squash it away'), 2, out)

    def test_skips_the_daily_cut_and_the_back_merge(self):
        self.commit('not conventional')
        for branch, target in (('mergeblock/auto-20261204-1600', 'main'), ('main', 'develop')):
            code, out = self.run_check(branch=branch, target=target, title='Mergeblock 04/12 16:08 (auto)')
            self.assertEqual(code, 0, out)
            self.assertIn('Skipped', out)


if __name__ == '__main__':
    unittest.main()
