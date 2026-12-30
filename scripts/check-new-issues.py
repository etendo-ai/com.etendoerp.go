#!/usr/bin/env python3
"""New Sonar issues of a pull request, also the ones on lines it did not change.

In a pull request analysis Sonar only shows the issues located on changed lines. A change can also
create an issue on an older line: an eighth constructor parameter is reported where the constructor
starts, a field left unused where it is declared. Those pull requests passed the quality gate and
the issue showed up in the base branch after the merge (ETP-6877).

This reads a BRANCH analysis of the same code and compares it with the base branch, issue by issue
(rule, file and hash of the line), in the files the pull request touches. An issue the base branch
has or had recently (Sonar keeps the closed ones for a while) is not new, so a pull request behind
its base is not blamed for what the base already fixed.

Usage:
  scripts/check-new-issues.py --branch <analysed branch> --base-branch <branch> --base-ref <git ref>
      [--report-task <file>] [--project-key <key>] [--wait-timeout <seconds>]
Env: SONAR_HOST_URL, SONAR_TOKEN (needs Browse permission on the project).
Exit: 0 no new issues, 1 new issues or they could not be evaluated, 2 usage error.
"""
import argparse
import collections
import importlib.util
import os
import subprocess
import sys
import urllib.parse

HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location('compare_sonar_coverage', os.path.join(HERE, 'compare-sonar-coverage.py'))
gate = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(gate)

PAGE = 500


def changed_files(base_ref, run=subprocess.run):
    """{path now: path in the base} of the files the pull request adds, changes or renames."""
    out = run(['git', 'diff', '--name-status', '-z', '-M', f'{base_ref}...HEAD'], check=True,
              capture_output=True, text=True).stdout.split('\0')
    files, i = {}, 0
    while i < len(out) and out[i]:
        status = out[i][0]
        if status in 'RC':
            files[out[i + 2]] = out[i + 1]
            i += 3
            continue
        if status != 'D':
            files[out[i + 1]] = out[i + 1]
        i += 2
    return files


def fetch(sonar, project, branch, paths, **extra):
    """The issues of those files. Filtered here: Sonar rejects a query that mixes main and test files."""
    issues, page = [], 1
    while True:
        data = sonar.get('/api/issues/search', componentKeys=project, branch=branch, ps=PAGE, p=page, **extra)
        issues += data.get('issues') or []
        if page * PAGE >= (data.get('total') or 0):
            break
        page += 1
    wanted = {f'{project}:{p}' for p in paths}
    return [i for i in issues if i['component'] in wanted]


def identity(issue, project, renamed=None):
    path = issue['component'][len(project) + 1:]
    return issue['rule'], (renamed or {}).get(path, path), issue.get('hash') or ''


def new_issues(current, base, project, files):
    """The issues of `current` beyond those of `base` with the same rule, file and line content."""
    known = collections.Counter(identity(i, project) for i in base)
    found = []
    for issue in current:
        key = identity(issue, project, files)
        if known[key] > 0:
            known[key] -= 1
        else:
            found.append(issue)
    return found


def run(args, env, sonar, out, files):
    def failed(message):
        out.write(f'❌ The new issues could not be evaluated: {message}\n')
        return 1

    out.write('\n## New issues, on any line of the changed files\n\n')
    if not files:
        out.write('✅ No files to check.\n')
        return 0
    try:
        if args.report_task:
            task = gate.read_properties(args.report_task).get('ceTaskId', '')
            if not task:
                return failed(f'no ceTaskId in {args.report_task}')
            status = gate.wait_for_task(sonar, task, args.wait_timeout)
            if status != 'SUCCESS':
                return failed(f'the SonarQube analysis ended {status}')
        current = fetch(sonar, args.project_key, args.branch, files, resolved='false')
        base = fetch(sonar, args.project_key, args.base_branch, files.values())
    except (gate.NotFound, gate.SonarError, OSError) as error:
        return failed(error)
    found = new_issues(current, base, args.project_key, files)
    if not found:
        out.write(f'✅ None ({len(files)} files compared with {args.base_branch}).\n')
        return 0
    out.write(f'❌ {len(found)} new. Fix them, or mark them in Sonar if they are false positives:\n\n')
    for i in sorted(found, key=lambda i: (i['component'], i.get('line') or 0)):
        query = urllib.parse.urlencode({'id': args.project_key, 'branch': args.branch, 'open': i['key']})
        path = i['component'][len(args.project_key) + 1:]
        out.write(f"- **{i['severity']}** `{path}:{i.get('line', '-')}` {i['message']} "
                  f"({i['rule']}) [Sonar]({env.get('SONAR_HOST_URL', '').rstrip('/')}/project/issues?{query})\n")
    return 1


def parse(argv):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--branch', required=True)
    parser.add_argument('--base-branch', required=True)
    parser.add_argument('--base-ref', required=True)
    parser.add_argument('--report-task', default='')
    parser.add_argument('--project-key', default='')
    parser.add_argument('--wait-timeout', type=int, default=gate.DEFAULT_WAIT_TIMEOUT)
    return parser.parse_args(argv)


def main(argv=None, env=None):
    args = parse(argv)
    env = os.environ if env is None else env
    if not args.project_key:
        args.project_key = gate.read_properties(
            os.path.join(os.path.dirname(HERE), 'sonar-project.properties')).get('sonar.projectKey', '')
    if not env.get('SONAR_HOST_URL') or not env.get('SONAR_TOKEN'):
        print('❌ SONAR_HOST_URL and SONAR_TOKEN are required.')
        return 2
    try:
        files = changed_files(args.base_ref)
    except subprocess.CalledProcessError as error:
        print(f'❌ git diff against {args.base_ref} failed: {error.stderr}')
        return 1
    return run(args, env, gate.Sonar(env['SONAR_HOST_URL'], env['SONAR_TOKEN']), sys.stdout, files)


if __name__ == '__main__':
    sys.exit(main())
