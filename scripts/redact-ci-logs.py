#!/usr/bin/env python3
"""Redact CI secrets from the logs a public repo is about to upload as artifacts (ETP-6471).

Usage: redact-ci-logs.py PATH...   (files or directories; directories are walked, symlinks skipped)

The secrets are the values of every environment variable whose name starts with REDACT_. Each is
redacted as written and in the forms a log can carry it in: HTML-escaped, JSON-escaped and
URL-encoded. A multi-line value (an SSH key) is also redacted line by line. A value or line shorter
than 6 characters is skipped, with a warning naming the variable: replacing such a string would
garble the logs. A .gz file (a rotated openbravo.log) is decompressed, redacted and recompressed.
Prints where and how many times, never a value.

Fails closed. A file that cannot be read, redacted or written back (a corrupt .gz, a write error)
is emptied, or deleted if it cannot be emptied, so it is never uploaded unredacted. The exit status
is 1 only when such a file could be neither emptied nor deleted; the workflow uploads only after
this step succeeded.

The same file lives in com.etendoerp.go and etendo_schema_forge (scripts/): keep them identical.
"""
import gzip
import html
import json
import os
import sys
import urllib.parse

MIN_LENGTH = 6
MARK = b'[REDACTED]'
UNREDACTABLE = b'[REDACTED] ETP-6471: this file could not be redacted, so its content was removed.\n'


def secret_forms(name, value):
    """Every byte string to replace for one secret; warns (no value) about the parts too short."""
    parts = [value] + ([line.strip() for line in value.splitlines()] if '\n' in value else [])
    forms = set()
    for part in parts:
        if not part:
            continue
        if len(part) < MIN_LENGTH:
            print(f'::warning::{name}: a value or line shorter than {MIN_LENGTH} characters is not redacted.')
            continue
        for form in (part, html.escape(part), json.dumps(part)[1:-1], urllib.parse.quote(part)):
            forms.add(form.encode())
    return forms


def collect_secrets(environ):
    forms = set()
    for name, value in sorted(environ.items()):
        if name.startswith('REDACT_') and value:
            forms |= secret_forms(name, value)
    return sorted(forms, key=len, reverse=True)  # a secret that contains another goes first


def files_under(path):
    if os.path.islink(path):
        return
    if os.path.isfile(path):
        yield path
    elif os.path.isdir(path):
        for root, _dirs, names in os.walk(path):
            for name in names:
                file = os.path.join(root, name)
                if not os.path.islink(file):
                    yield file


def redact_file(file, secrets):
    """Number of occurrences replaced in one file. Raises when the file cannot be redacted."""
    compressed = file.endswith('.gz')
    with open(file, 'rb') as handle:
        raw = handle.read()
    data = gzip.decompress(raw) if compressed else raw
    count = 0
    for secret in secrets:
        hits = data.count(secret)
        if hits:
            count += hits
            data = data.replace(secret, MARK)
    if count:
        with open(file, 'wb') as handle:
            handle.write(gzip.compress(data) if compressed else data)
    return count


def neutralize(file):
    """Empties a file that could not be redacted, or deletes it. False when neither worked."""
    try:
        with open(file, 'wb') as handle:
            handle.write(gzip.compress(UNREDACTABLE) if file.endswith('.gz') else UNREDACTABLE)
        return True
    except Exception:  # noqa: BLE001 - any failure: fall back to deleting it
        pass
    try:
        os.remove(file)
        return True
    except Exception:  # noqa: BLE001
        return False


def main(paths, environ=None):
    secrets = collect_secrets(os.environ if environ is None else environ)
    if not secrets:
        print('No secret to redact.')
        return 0
    total = 0
    stuck = []
    for path in paths:
        for file in files_under(path):
            try:
                count = redact_file(file, secrets)
            except Exception as error:  # noqa: BLE001 - fail closed on anything
                kind = type(error).__name__
                if neutralize(file):
                    print(f'::warning::Could not redact {file} ({kind}): its content was removed.')
                else:
                    print(f'::error::Could not redact, empty or delete {file} ({kind}).')
                    stuck.append(file)
                continue
            if count:
                total += count
                print(f'::warning::Redacted {count} occurrence(s) of a CI secret in {file}: something logs a secret, find and fix it.')
    print(f'Redaction done: {total} occurrence(s) replaced.')
    return 1 if stuck else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
