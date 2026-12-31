#!/usr/bin/env python3
"""CI check: every column of the module's DB model has its row in the Application Dictionary.

`./gradlew export.database` refuses to validate the module when a column that exists in
src-db/database/model has no AD_COLUMN row (Core DatabaseValidator, NOT_EXIST_IN_AD, an error):
ETP-6989 and ETP-6994 were both a column added to the model without its AD registration. This
check reads the committed XML only (no DB, no build), so it runs in seconds:

  1. model/tables/*.xml: for a table registered in sourcedata/AD_TABLE.xml, every <column> must
     have an AD_COLUMN row of that AD_TABLE_ID with the same COLUMNNAME (case-insensitive).
  2. model/modifiedTables/*.xml (core tables the module extends): every <column> must have an
     AD_COLUMN row with that COLUMNNAME. The core AD_TABLE ids are not in this repo, so the table
     is not compared: an EM_ column registered on another table would pass (known limitation).

A table that has no AD_TABLE row is skipped: core only warns for those, and some ETGO tables are
deliberately outside the AD (follow-up: Decide whether the ETGO tables outside the AD get
registered).

Usage:
  scripts/check-ad-columns.py [--root <module dir>]
Prints a ::error per missing column and exits 1 when there is any.
"""

import argparse
import glob
import os
import re
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..'))
MODEL = os.path.join('src-db', 'database', 'model')
SOURCEDATA = os.path.join('src-db', 'database', 'sourcedata')

RECORD_RE = r'<{tag}>(.*?)</{tag}>'
TABLE_RE = re.compile(r'<table name="([^"]+)"')
COLUMN_RE = re.compile(r'<column name="([^"]+)"')


def read(path):
    with open(path, encoding='utf-8') as f:
        return f.read()


def field(record, name):
    m = re.search(r'<%s><!\[CDATA\[(.*?)\]\]></%s>' % (name, name), record, re.S)
    return m.group(1) if m else None


def records(root, filename, tag):
    path = os.path.join(root, SOURCEDATA, filename)
    if not os.path.isfile(path):
        return []
    return re.findall(RECORD_RE.format(tag=tag), read(path), re.S)


def find_missing(root):
    """['TABLE.COLUMN', ...] for the model columns with no AD_COLUMN row."""
    tables = {}
    for rec in records(root, 'AD_TABLE.xml', 'AD_TABLE'):
        tables[(field(rec, 'TABLENAME') or '').upper()] = field(rec, 'AD_TABLE_ID')
    by_table, all_names = {}, set()
    for rec in records(root, 'AD_COLUMN.xml', 'AD_COLUMN'):
        name = (field(rec, 'COLUMNNAME') or '').upper()
        by_table.setdefault(field(rec, 'AD_TABLE_ID'), set()).add(name)
        all_names.add(name)

    missing = []
    for path in sorted(glob.glob(os.path.join(root, MODEL, 'tables', '*.xml'))):
        src = read(path)
        for table in TABLE_RE.findall(src):
            table_id = tables.get(table.upper())
            if table_id is None:
                continue
            for column in COLUMN_RE.findall(src):
                if column.upper() not in by_table.get(table_id, set()):
                    missing.append('%s.%s' % (table, column))
    for path in sorted(glob.glob(os.path.join(root, MODEL, 'modifiedTables', '*.xml'))):
        src = read(path)
        for table in TABLE_RE.findall(src):
            for column in COLUMN_RE.findall(src):
                if column.upper() not in all_names:
                    missing.append('%s.%s' % (table, column))
    return missing


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    parser.add_argument('--root', default=ROOT)
    args = parser.parse_args(argv)
    missing = find_missing(args.root)
    for item in missing:
        print('::error file=src-db/database/sourcedata/AD_COLUMN.xml::%s is in the DB model but has '
              'no AD_COLUMN row (register it with its AD_ELEMENT; ids from `make uuid`)' % item)
    if missing:
        return 1
    print('Every model column has its AD_COLUMN row.')
    return 0


if __name__ == '__main__':
    sys.exit(main())
