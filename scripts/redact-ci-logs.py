#!/usr/bin/env python3
"""Redact CI secrets from the logs a public repo is about to upload as artifacts (ETP-6471).

Usage: redact-ci-logs.py PATH...   (files or directories; directories are walked, symlinks skipped)

The secrets are the values of every environment variable whose name starts with REDACT_. Values
shorter than 6 characters are skipped: replacing such a string would garble the logs. A .gz file
(a rotated openbravo.log) is decompressed, redacted and recompressed. Prints where and how many
times, never a value. Always exits 0: a redacted file is the safe state, and the warning says
that something logs a secret and must be fixed.

The same file lives in com.etendoerp.go and etendo_schema_forge (scripts/): change both.
"""
import gzip
import os
import sys

MIN_LENGTH = 6
MARK = b'[REDACTED]'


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


def main(paths):
    secrets = sorted({value.encode() for name, value in os.environ.items()
                      if name.startswith('REDACT_') and len(value) >= MIN_LENGTH}, key=len, reverse=True)
    if not secrets:
        print('No secret to redact.')
        return
    total = 0
    for path in paths:
        for file in files_under(path):
            compressed = file.endswith('.gz')
            try:
                with open(file, 'rb') as handle:
                    raw = handle.read()
                data = gzip.decompress(raw) if compressed else raw
            except (OSError, EOFError) as error:
                print(f'::warning::Could not read {file} to redact it: {error}')
                continue
            count = 0
            for secret in secrets:
                hits = data.count(secret)
                if hits:
                    count += hits
                    data = data.replace(secret, MARK)
            if count:
                with open(file, 'wb') as handle:
                    handle.write(gzip.compress(data) if compressed else data)
                total += count
                print(f'::warning::Redacted {count} occurrence(s) of a CI secret in {file}: something logs a secret, find and fix it.')
    print(f'Redaction done: {total} occurrence(s) replaced.')


if __name__ == '__main__':
    main(sys.argv[1:])
