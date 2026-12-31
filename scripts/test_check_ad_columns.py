# @covers scripts/check-ad-columns.py
"""Unit tests for scripts/check-ad-columns.py.

Run from the module root:  python3 -m unittest discover -s scripts
"""

import contextlib
import importlib.util
import io
import os
import tempfile
import unittest

_SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'check-ad-columns.py')
_spec = importlib.util.spec_from_file_location('check_ad_columns', _SCRIPT)
checker = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(checker)

TABLE_ID = 'AAAA'


def model(table, columns):
    cols = ''.join('<column name="%s" type="VARCHAR"/>' % c for c in columns)
    return '<database><table name="%s">%s</table></database>' % (table, cols)


def ad_table(name, table_id=TABLE_ID):
    return ('<AD_TABLE><AD_TABLE_ID><![CDATA[%s]]></AD_TABLE_ID><TABLENAME><![CDATA[%s]]>'
            '</TABLENAME></AD_TABLE>' % (table_id, name))


def ad_column(name, table_id=TABLE_ID):
    return ('<AD_COLUMN><AD_COLUMN_ID><![CDATA[C]]></AD_COLUMN_ID><COLUMNNAME><![CDATA[%s]]>'
            '</COLUMNNAME><AD_TABLE_ID><![CDATA[%s]]></AD_TABLE_ID></AD_COLUMN>' % (name, table_id))


class Fixture:
    def __init__(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = self._tmp.name

    def write(self, rel, content):
        path = os.path.join(self.root, rel)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, 'w', encoding='utf-8') as f:
            f.write(content)

    def build(self, kind, table, columns, ad_tables=(), ad_columns=()):
        self.write('src-db/database/model/%s/%s.xml' % (kind, table), model(table, columns))
        self.write('src-db/database/sourcedata/AD_TABLE.xml', ''.join(ad_tables))
        self.write('src-db/database/sourcedata/AD_COLUMN.xml', ''.join(ad_columns))

    def run(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = checker.main(['--root', self.root])
        return code, out.getvalue()


class CheckAdColumnsTest(unittest.TestCase):
    def test_every_column_registered_passes(self):
        f = Fixture()
        f.build('tables', 'ETGO_X', ['ETGO_X_ID', 'NAME'], [ad_table('ETGO_X')],
                [ad_column('Etgo_X_ID'), ad_column('Name')])
        self.assertEqual(f.run()[0], 0)

    def test_missing_column_is_reported(self):
        f = Fixture()
        f.build('tables', 'ETGO_PAYMENT', ['ETGO_PAYMENT_ID', 'TAX_BASE'], [ad_table('ETGO_PAYMENT')],
                [ad_column('Etgo_Payment_ID')])
        code, out = f.run()
        self.assertEqual(code, 1)
        self.assertIn('ETGO_PAYMENT.TAX_BASE', out)
        self.assertNotIn('ETGO_PAYMENT_ID is', out)

    def test_columnname_case_is_ignored(self):
        f = Fixture()
        f.build('tables', 'ETGO_X', ['TAX_BASE'], [ad_table('ETGO_X')], [ad_column('Tax_Base')])
        self.assertEqual(f.run()[0], 0)

    def test_table_outside_the_ad_is_skipped(self):
        f = Fixture()
        f.build('tables', 'ETGO_GO_SESSION', ['ETGO_GO_SESSION_ID'], [], [])
        self.assertEqual(f.run()[0], 0)

    def test_modified_table_column_needs_its_row(self):
        f = Fixture()
        f.build('modifiedTables', 'C_BPARTNER', ['EM_ETGO_FLAG'], [], [])
        code, out = f.run()
        self.assertEqual(code, 1)
        self.assertIn('C_BPARTNER.EM_ETGO_FLAG', out)
        f.build('modifiedTables', 'C_BPARTNER', ['EM_ETGO_FLAG'], [], [ad_column('EM_Etgo_Flag', 'OTHER')])
        self.assertEqual(f.run()[0], 0)

    def test_row_of_another_table_does_not_count_for_a_registered_table(self):
        f = Fixture()
        f.build('tables', 'ETGO_X', ['NAME'], [ad_table('ETGO_X')], [ad_column('Name', 'OTHER')])
        code, out = f.run()
        self.assertEqual(code, 1)
        self.assertIn('ETGO_X.NAME', out)


if __name__ == '__main__':
    unittest.main()
