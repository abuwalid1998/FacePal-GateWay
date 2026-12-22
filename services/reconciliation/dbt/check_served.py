"""The dashboard's queries (ADR-0039, ADR-0044), run on the models test.sh just built.

The reconciliation service serves RP-08, RP-19 and RP-21 to RP-24 with the SQL files in
src/main/resources/lakehouse, exactly as written, against Trino. Here each runs on DuckDB for one
fixture bank and must give, row for row and in order, the hand-worked results in seeds/expected
cut to that bank: the queries and the models cannot drift apart. Usage: check_served.py DB_PATH
"""
import pathlib
import re
import sys

import duckdb

SQL = pathlib.Path(__file__).resolve().parent.parent / "src/main/resources/lakehouse"
WIDE = {"from": "2000-01-01", "to": "2100-12-31", "merchant": "", "month": "2026-12-01"}
# report: (bank, expected table, the bank's column there, extra condition on the expected rows)
CASES = {
    "RP-21": ("sbkb", "expected_settlement_reconciliation", "tenant_id", "true", "business_date, rail, run_id"),
    "RP-22": ("sbkb", "expected_reconciliation_breaks", "tenant_id", "is_open = 'true'", "business_date, break_id"),
    "RP-23": ("sbka", "expected_fee_statement_by_merchant", "merchant_tenant_id", "true", "billing_month, merchant_id, currency"),
    "RP-24": ("sbkb", "expected_revenue_share_statement", "payer_tenant_id", "true", "billing_month, currency"),
    # RP-08 and RP-19 (ADR-0050): every month of the bank's merchants.
    "RP-08": ("sbka", "expected_merchant_activity", "merchant_tenant_id", "true", "statement_month, merchant_id, currency"),
    "RP-19": ("sbkb", "expected_merchant_activity", "merchant_tenant_id", "true", "statement_month, merchant_id, currency"),
    # ME-01 (ADR-0044): the Merchants page's month, served by listMerchantActivity.
    "merchant-activity": ("sbka", "expected_merchant_activity", "merchant_tenant_id", "statement_month = '2026-12-01'", "merchant_id, currency"),
}


def bind(sql, values):
    """Comment lines dropped, then :name to ?, in order of appearance, as LakehouseReports.kt does."""
    sql = "\n".join(line for line in sql.splitlines() if not line.lstrip().startswith("--"))
    names = re.findall(r":([a-z]+)\b", sql)
    return re.sub(r":([a-z]+)\b", "?", sql), [values[n] for n in names]


def text(v):
    return None if v is None else str(v)


def main(db):
    con = duckdb.connect(db, read_only=True)
    failures = 0
    for report, (bank, table, column, where, order) in CASES.items():
        sql, params = bind((SQL / f"{report}.sql").read_text(), {**WIDE, "bank": bank})
        cur = con.execute(sql, params)
        columns = [d[0] for d in cur.description]
        served = [[text(v) for v in row] for row in cur.fetchall()]
        expected = con.execute(
            f"select {', '.join(columns)} from expected.{table} where {column} = ? and {where} order by {order}", [bank]
        ).fetchall()
        expected = [list(row) for row in expected]
        if not served or served != expected:
            failures += 1
            print(f"{report}: served {served} but expected {expected}", file=sys.stderr)
        else:
            print(f"{report}: {len(served)} rows as expected")
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main(sys.argv[1])
