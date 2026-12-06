#!/usr/bin/env python3
"""Copy an existing account0 SQLite database (pre-P15, data/account0.db) into an EMPTY, Flyway-migrated Postgres database.

The SQLite file is opened READ-ONLY and never modified. The target must have been migrated by account0 (start the app
once on it, so flyway_schema_history shows V1..V16) and hold nothing but the migration seed rows (tenant 1, its
default setting and company profile) — those are replaced by the copied rows.

What it does, in one transaction:
  * every table present in both databases (flyway_schema_history and sqlite_sequence skipped), parents before children
    (order from the Postgres foreign keys), ids kept, only the columns both sides have;
  * values coerced to the Postgres column type (SQLite's type affinity let '12' sit in an INTEGER column);
  * document.stored_path rewritten from an absolute path (…/data/documents/<sha256>.<ext>) to the store key
    "<sha256>.<ext>" (DocumentStore contract: LocalFolderStore resolves it under ACCOUNT0_DATA_DIR/documents, GcsStore
    uses it as the object name) — copy the files themselves with the app's document store, not this script;
  * identity sequences reset to MAX(id) so new rows continue after the copied ones;
  * row counts compared per table (exit 1 on any difference; nothing is committed then).

Usage (stop ./run.sh first so the SQLite file is quiet):
  uv run --with 'psycopg[binary]' python scripts/sqlite-to-postgres.py [data/account0.db] [--dsn postgresql://...]
Connection without --dsn: ACCOUNT0_DB_HOST (127.0.0.1), ACCOUNT0_DB_PORT (5432), ACCOUNT0_DB_NAME (account0),
ACCOUNT0_DB_USER (OS user), ACCOUNT0_DB_PASSWORD, ACCOUNT0_DB_SSLMODE (disable).
"""
from __future__ import annotations

import argparse
import getpass
import os
import re
import sqlite3
import sys
from pathlib import Path

import psycopg

SKIP_TABLES = {"flyway_schema_history", "sqlite_sequence"}
INT_TYPES = {"bigint", "integer", "smallint"}


def connect_pg(dsn: str | None) -> psycopg.Connection:
    if dsn:
        return psycopg.connect(dsn)
    return psycopg.connect(
        host=os.environ.get("ACCOUNT0_DB_HOST") or "127.0.0.1",
        port=int(os.environ.get("ACCOUNT0_DB_PORT") or 5432),
        dbname=os.environ.get("ACCOUNT0_DB_NAME") or "account0",
        user=os.environ.get("ACCOUNT0_DB_USER") or getpass.getuser(),
        password=os.environ.get("ACCOUNT0_DB_PASSWORD") or None,
        sslmode=os.environ.get("ACCOUNT0_DB_SSLMODE") or "disable",
    )


def pg_tables(cur) -> dict[str, dict[str, str]]:
    cur.execute(
        """SELECT c.table_name, c.column_name, c.data_type FROM information_schema.columns c
           JOIN information_schema.tables t ON t.table_schema = c.table_schema AND t.table_name = c.table_name
           WHERE c.table_schema = current_schema() AND t.table_type = 'BASE TABLE' ORDER BY c.table_name, c.ordinal_position"""
    )
    out: dict[str, dict[str, str]] = {}
    for table, col, typ in cur.fetchall():
        out.setdefault(table, {})[col] = typ
    return out


def fk_order(cur, tables: list[str]) -> list[str]:
    """Parents first (Kahn's algorithm over the Postgres foreign keys; self-references ignored)."""
    cur.execute(
        """SELECT cl.relname, ref.relname FROM pg_constraint co
           JOIN pg_class cl ON cl.oid = co.conrelid JOIN pg_class ref ON ref.oid = co.confrelid
           JOIN pg_namespace n ON n.oid = cl.relnamespace
           WHERE co.contype = 'f' AND n.nspname = current_schema()"""
    )
    deps = {t: set() for t in tables}
    for child, parent in cur.fetchall():
        if child in deps and parent in deps and child != parent:
            deps[child].add(parent)
    order: list[str] = []
    ready = sorted(t for t, d in deps.items() if not d)
    while ready:
        t = ready.pop(0)
        order.append(t)
        for c, d in deps.items():
            if t in d:
                d.discard(t)
                if not d and c not in order and c not in ready:
                    ready.append(c)
        ready.sort()
    if len(order) != len(tables):
        raise SystemExit(f"foreign-key cycle among: {sorted(set(tables) - set(order))}")
    return order


def coerce(value, pg_type: str, where: str):
    if value is None:
        return None
    if pg_type in INT_TYPES:
        if isinstance(value, bool):
            return int(value)
        if isinstance(value, int):
            return value
        if isinstance(value, float) and value.is_integer():
            return int(value)
        if isinstance(value, str):
            s = value.strip()
            if s == "":
                return None
            if re.fullmatch(r"[-+]?\d+", s):
                return int(s)
            if re.fullmatch(r"[-+]?\d+\.0*", s):
                return int(float(s))
        raise SystemExit(f"{where}: {value!r} does not fit the Postgres {pg_type} column")
    if pg_type == "text":
        if isinstance(value, bytes):
            return value.decode("utf-8")
        if isinstance(value, float):
            return repr(value)
        return value if isinstance(value, str) else str(value)
    return value


def store_key(stored_path: str | None) -> str | None:
    """Absolute/relative document path -> store key = its file name '<sha256>.<ext>' (what DocumentStore.keyOf does)."""
    if stored_path is None or stored_path.strip() == "":
        return stored_path
    return os.path.basename(stored_path.strip().replace("\\", "/"))


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("sqlite_path", nargs="?", default="data/account0.db", help="SQLite file (opened read-only)")
    ap.add_argument("--dsn", help="Postgres connection string (default: from ACCOUNT0_DB_* env)")
    args = ap.parse_args()

    src_path = Path(args.sqlite_path).resolve()
    if not src_path.is_file():
        print(f"SQLite file not found: {src_path}", file=sys.stderr)
        return 2
    src = sqlite3.connect(f"{src_path.as_uri()}?mode=ro", uri=True)
    src.row_factory = sqlite3.Row
    s_tables = [r[0] for r in src.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")]

    with connect_pg(args.dsn) as pg, pg.cursor() as cur:
        cur.execute("SELECT to_regclass('flyway_schema_history') IS NOT NULL")
        if not cur.fetchone()[0]:
            print("target has no flyway_schema_history: start account0 once on it (Flyway migrates V1..V16), then rerun", file=sys.stderr)
            return 2
        cur.execute("SELECT MAX(CAST(version AS INTEGER)) FROM flyway_schema_history WHERE success")
        print(f"target: {pg.info.dbname} on {pg.info.host}:{pg.info.port}, schema version {cur.fetchone()[0]}")

        pg_cols = pg_tables(cur)
        common = [t for t in s_tables if t in pg_cols and t not in SKIP_TABLES]
        missing = sorted(t for t in s_tables if t not in pg_cols and t not in SKIP_TABLES)
        if missing:
            print(f"WARNING: SQLite tables without a Postgres table (not copied): {', '.join(missing)}")
        order = fk_order(cur, common)

        # empty = nothing beyond the migration seeds (tenant 1, its setting(s), its company_profile)
        seeds = {"tenant": "id = 1", "setting": "tenant_id = 1", "company_profile": "tenant_id = 1"}
        busy = []
        for t in order:
            cur.execute(f'SELECT COUNT(*) FROM "{t}"' + (f" WHERE NOT ({seeds[t]})" if t in seeds else ""))
            n = cur.fetchone()[0]
            if n:
                busy.append(f"{t}={n}")
        if busy:
            print("target is not empty (" + ", ".join(busy) + "): use a freshly migrated database", file=sys.stderr)
            return 2
        for t in reversed(order):
            cur.execute(f'DELETE FROM "{t}"')

        counts = []
        for t in order:
            s_cols = [r[1] for r in src.execute(f'PRAGMA table_info("{t}")')]
            cols = [c for c in s_cols if c in pg_cols[t]]
            only_sqlite = [c for c in s_cols if c not in pg_cols[t]]
            if only_sqlite:
                print(f"WARNING: {t}: SQLite-only columns not copied: {', '.join(only_sqlite)}")
            rows = src.execute(f'SELECT {", ".join(chr(34) + c + chr(34) for c in cols)} FROM "{t}" ORDER BY rowid').fetchall()
            out = []
            for i, r in enumerate(rows):
                vals = [coerce(r[c], pg_cols[t][c], f"{t} row {i + 1} column {c}") for c in cols]
                if t == "document" and "stored_path" in cols:
                    k = cols.index("stored_path")
                    vals[k] = store_key(vals[k])
                out.append(vals)
            if out:
                cur.executemany(
                    f'INSERT INTO "{t}" ({", ".join(chr(34) + c + chr(34) for c in cols)}) VALUES ({", ".join(["%s"] * len(cols))})',
                    out,
                )
            if "id" in pg_cols[t]:
                cur.execute("SELECT pg_get_serial_sequence(%s, 'id')", (t,))
                seq = cur.fetchone()[0]
                if seq:
                    cur.execute(f'SELECT setval(%s, COALESCE((SELECT MAX(id) FROM "{t}"), 1), (SELECT MAX(id) FROM "{t}") IS NOT NULL)', (seq,))
            cur.execute(f'SELECT COUNT(*) FROM "{t}"')
            counts.append((t, len(rows), cur.fetchone()[0]))

        w = max(len(t) for t, _, _ in counts)
        print(f"{'table'.ljust(w)}  sqlite  postgres")
        bad = []
        for t, s, p in counts:
            print(f"{t.ljust(w)}  {s:6d}  {p:8d}{'' if s == p else '  MISMATCH'}")
            if s != p:
                bad.append(t)
        if bad:
            pg.rollback()
            print(f"row counts differ for {', '.join(bad)}: rolled back, nothing copied", file=sys.stderr)
            return 1
        pg.commit()
    src.close()
    print(f"copied {sum(s for _, s, _ in counts)} rows in {len(counts)} tables; document.stored_path now holds store keys "
          f"(<sha256>.<ext>) - put the files under ACCOUNT0_DATA_DIR/documents (local) or in the bucket (hosted)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
