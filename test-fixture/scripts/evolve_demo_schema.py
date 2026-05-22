#!/usr/bin/env python3
"""
Evolve the demo `customers` table to populate the Schema-evolution
tab (issue #97) with one row of every non-destructive change kind
the iceberg spec exposes.

The flow is idempotent: each step checks whether the change has
already been applied and skips it instead of raising. Reruns
therefore converge to the same schema regardless of how many times
the script is invoked.

Operations, in order:

  v2: ADD         archival_metadata.bytes_received (int, nullable)
                  -- volume tracking for the archive SLA.
  v3: TYPE CHANGE archival_metadata.bytes_received int -> long
                  -- production archive volumes exceeded the int range.
  v4: RENAME      value_bytes -> raw_payload
                  -- operator-friendly name; the stable iceberg
                     column id is preserved so historical metadata
                     readers still resolve the column.

Only `customers` is evolved on purpose so the Schema-evolution tab on
that table is visually busy while `orders` / `shipments` remain at
their kafka-connect-evolved baseline (v1) for comparison.
"""

from __future__ import annotations

import sys
from typing import Optional

from pyiceberg.catalog import load_catalog
from pyiceberg.types import IntegerType, LongType


CATALOG_URI = "http://localhost:8181"
NAMESPACE = "demo"
TABLE = "customers"
TARGET_IDENT = f"{NAMESPACE}.{TABLE}"

ARCHIVAL_FIELD = "archival_metadata"
NEW_NESTED_FIELD = "bytes_received"
NESTED_PATH = (ARCHIVAL_FIELD, NEW_NESTED_FIELD)

RENAME_FROM = "value_bytes"
RENAME_TO = "raw_payload"


def load_demo_catalog():
    return load_catalog(
        "demo",
        **{
            "type": "rest",
            "uri": CATALOG_URI,
            "s3.endpoint": "http://localhost:4566",
            "s3.access-key-id": "test",
            "s3.secret-access-key": "test",
            "s3.region": "us-east-1",
            "s3.path-style-access": "true",
        },
    )


def find_field(schema, *path: str) -> Optional[object]:
    """Walk a nested NestedField path; return the inner field or None."""
    current = None
    for level, name in enumerate(path):
        haystack = schema if level == 0 else (
            current.field_type.fields if current is not None else []
        )
        if level == 0:
            current = next((f for f in schema.fields if f.name == name), None)
        else:
            children = current.field_type.fields if current is not None else []
            current = next((f for f in children if f.name == name), None)
        if current is None:
            return None
    return current


def add_archival_bytes_received(table) -> bool:
    """Add archival_metadata.bytes_received as int (nullable). Returns
    True if a commit was issued, False if the field already exists."""
    if find_field(table.schema(), *NESTED_PATH) is not None:
        print(f"  v2 add: {NESTED_PATH} already present, skipping")
        return False
    with table.update_schema() as upd:
        upd.add_column(
            path=NESTED_PATH,
            field_type=IntegerType(),
            doc="Bytes received from upstream during archival; "
                "v3 widened to long after the int range was exceeded.",
            required=False,
        )
    print(f"  v2 add: archival_metadata.bytes_received int (nullable)")
    return True


def widen_archival_bytes_received(table) -> bool:
    """Promote int -> long on archival_metadata.bytes_received."""
    field = find_field(table.schema(), *NESTED_PATH)
    if field is None:
        print(f"  v3 type: {NESTED_PATH} missing -- run v2 first")
        return False
    if isinstance(field.field_type, LongType):
        print(f"  v3 type: {NESTED_PATH} already long, skipping")
        return False
    with table.update_schema() as upd:
        upd.update_column(path=NESTED_PATH, field_type=LongType())
    print(f"  v3 type: archival_metadata.bytes_received int -> long")
    return True


def rename_value_bytes(table) -> bool:
    """Rename value_bytes -> raw_payload (column id preserved)."""
    if find_field(table.schema(), RENAME_TO) is not None:
        print(f"  v4 rename: {RENAME_TO} already exists, skipping")
        return False
    if find_field(table.schema(), RENAME_FROM) is None:
        print(f"  v4 rename: {RENAME_FROM} missing; no rename to apply")
        return False
    with table.update_schema() as upd:
        upd.rename_column(path_from=RENAME_FROM, new_name=RENAME_TO)
    print(f"  v4 rename: {RENAME_FROM} -> {RENAME_TO}")
    return True


def main() -> int:
    print(f"Connecting to Iceberg REST catalog at {CATALOG_URI}...")
    catalog = load_demo_catalog()
    try:
        table = catalog.load_table(TARGET_IDENT)
    except Exception as exc:  # noqa: BLE001
        print(
            f"ERROR: could not load {TARGET_IDENT}: {exc}.\n"
            f"Run `make fixture-deploy` first to create the demo tables."
        )
        return 1

    print(f"Evolving schema for {TARGET_IDENT} (current schema-id "
          f"{table.schema().schema_id})...")
    add_archival_bytes_received(table.refresh())
    widen_archival_bytes_received(table.refresh())
    rename_value_bytes(table.refresh())

    table = catalog.load_table(TARGET_IDENT).refresh()
    print(
        f"\nDone. Live schema-id is now {table.schema().schema_id}.\n"
        f"Open http://localhost:8090/?catalog=iceberg-rest&schema=demo"
        f"&table=customers#schema-evolution to see the timeline."
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
