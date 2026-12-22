"""Exercise the actual exported schema, v8 migration and DAO queries on SQLite."""
import json
import re
import sqlite3
from pathlib import Path

root = Path(__file__).resolve().parents[1]
core = root / "app/src/main/java/com/lendtrack/app/core/database"
schema = json.loads(next(root.glob("app/schemas/*/7.json")).read_text())["database"]
db = sqlite3.connect(":memory:")
db.execute("PRAGMA foreign_keys=ON")
for table in schema["entities"]:
    for obj in [table, *table["indices"]]:
        db.execute(obj["createSql"].replace("${TABLE_NAME}", table["tableName"]))


def insert(table, **values):
    fields = db.execute(f"PRAGMA table_info({table})").fetchall()
    row = [values.get(name, 0 if kind != "TEXT" else "") for _, name, kind, *_ in fields]
    db.execute(f"INSERT INTO {table} VALUES ({','.join('?' * len(row))})", row)


insert("borrowers", id="b", name="Test")
for name, state in [("open", "ACTIVE"), ("closed", "CANCELLED")]:
    insert("loans", id=name, borrower_id="b", status=state)
    insert("installments", id=name, loan_id=name, amount=1500, amount_paid=300)
    insert("late_penalties", id=name, loan_id=name, installment_id=name, borrower_id="b", amount=100)
    insert("monthly_interest_charges", id=name, loan_id=name, borrower_id="b", amount=50)
insert("payments", id="p", loan_id="open", borrower_id="b", amount=300)
migration = (core / "migrations/Migrations.kt").read_text().split("val MIGRATION_7_8 =")[1]
db.execute(migration.split('"""')[1])
assert db.execute("SELECT amount FROM payments").fetchone() == (300,)
insert("fee_allocations", payment_id="p", kind="charge", target_id="open", amount=50)
try:
    insert("fee_allocations", payment_id="p", kind="charge", target_id="open", amount=50)
    raise AssertionError("duplicate fee accepted")
except sqlite3.IntegrityError:
    pass
queries = 0
for file in (core / "dao").glob("*.kt"):
    for match in re.finditer(r'@Query\(("""|")(.*?)\1\)', file.read_text(), re.S):
        sql = match.group(2)
        params = dict.fromkeys(re.findall(r':(\w+)', sql), 1)
        db.execute("EXPLAIN " + sql, params)
        queries += 1
assert queries >= 60
for dao, method, want in [("Installment", "observeTotalOutstanding", 1200),
                          ("LatePenalty", "observeTotalUnpaid", 100),
                          ("MonthlyInterestCharge", "observeTotalUnpaid", 50)]:
    src = (core / f"dao/{dao}Dao.kt").read_text().split("fun " + method)[0]
    query = src.split('"""')[-2]
    assert db.execute(query).fetchone() == (want,)
db.execute("DELETE FROM payments WHERE id='p'")
assert db.execute("SELECT COUNT(*) FROM fee_allocations").fetchone() == (0,)
assert not db.execute("PRAGMA foreign_key_check").fetchall()
print(f"Verified {queries} DAO queries, 7 to 8 migration, fee constraints and active totals")
