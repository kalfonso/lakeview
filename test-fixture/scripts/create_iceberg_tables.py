#!/usr/bin/env python3
"""
Create Iceberg tables with partitioning on nested kafka_metadata.timestamp field.

This script uses PyIceberg to create tables since Trino's CREATE TABLE syntax
doesn't support partitioning on nested struct fields.
"""

import os
import sys
from pyiceberg.catalog import load_catalog
from pyiceberg.schema import Schema
from pyiceberg.types import (
    NestedField,
    StructType,
    StringType,
    IntegerType,
    LongType,
    TimestamptzType,
    BinaryType,
)
from pyiceberg.partitioning import PartitionSpec, PartitionField
from pyiceberg.transforms import DayTransform


def create_table_schema() -> Schema:
    """Create the Iceberg table schema with nested metadata structs."""
    return Schema(
        # Kafka metadata (nested struct from KafkaMetadataTransform SMT)
        # Includes headers map for ce_schemaid header
        NestedField(
            field_id=1,
            name="kafka_metadata",
            field_type=StructType(
                NestedField(field_id=2, name="topic", field_type=StringType(), required=False),
                NestedField(field_id=3, name="partition", field_type=IntegerType(), required=False),
                NestedField(field_id=4, name="offset", field_type=LongType(), required=False),
                NestedField(field_id=5, name="timestamp", field_type=TimestamptzType(), required=False),
            ),
            required=False,
        ),
        # Archival metadata (nested struct from ArchivalMetadataTransform SMT)
        NestedField(
            field_id=6,
            name="archival_metadata",
            field_type=StructType(
                NestedField(field_id=7, name="received_at", field_type=TimestamptzType(), required=False),
            ),
            required=False,
        ),
        # Raw Confluent wire-format bytes from IcebergConverter. Typed as
        # binary so the Schema tab surfaces it as `binary`; the converter
        # now writes raw bytes (Schema.OPTIONAL_BYTES_SCHEMA), not base64.
        NestedField(
            field_id=8,
            name="value_bytes",
            field_type=BinaryType(),
            required=False,
        ),
    )


def create_partition_spec() -> PartitionSpec:
    """Create partition spec on kafka_metadata.timestamp by day."""
    return PartitionSpec(
        PartitionField(
            source_id=5,  # kafka_metadata.timestamp field_id
            field_id=1000,  # partition field id
            transform=DayTransform(),
            name="kafka_metadata_timestamp_day",
        )
    )


def main():
    catalog_uri = os.environ.get("CATALOG_URI", "http://localhost:8181")
    s3_endpoint = os.environ.get("S3_ENDPOINT", "http://localhost:4566")
    namespace = "demo"
    tables = ["customers", "orders", "shipments"]

    print(f"Connecting to Iceberg REST catalog at {catalog_uri}...")

    # Load the REST catalog
    catalog = load_catalog(
        "demo",
        **{
            "type": "rest",
            "uri": catalog_uri,
            "s3.endpoint": s3_endpoint,
            "s3.access-key-id": "test",
            "s3.secret-access-key": "test",
            "s3.region": "us-east-1",
            "s3.path-style-access": "true",
        }
    )

    # Create namespace if it doesn't exist
    try:
        catalog.create_namespace(namespace)
        print(f"Created namespace: {namespace}")
    except Exception as e:
        if "already exists" in str(e).lower() or "AlreadyExistsException" in str(e):
            print(f"Namespace {namespace} already exists")
        else:
            print(f"Note: {e}")

    schema = create_table_schema()
    partition_spec = create_partition_spec()

    for table_name in tables:
        table_identifier = f"{namespace}.{table_name}"
        print(f"\nCreating table: {table_identifier}")

        try:
            # Skip if the table already exists (idempotent).
            try:
                catalog.load_table(table_identifier)
                print(f"  Table {table_name} already exists, skipping")
                continue
            except Exception:
                pass  # Table doesn't exist, create it.

            # Create the table with partitioning
            table = catalog.create_table(
                identifier=table_identifier,
                schema=schema,
                partition_spec=partition_spec,
                properties={
                    "write.format.default": "parquet",
                },
            )
            print(f"  Table {table_name} created successfully with partitioning on kafka_metadata.timestamp (day)")
            print(f"  Schema: {table.schema()}")
            print(f"  Partition spec: {table.spec()}")

        except Exception as e:
            print(f"  Error creating table {table_name}: {e}")
            sys.exit(1)

    print("\nAll tables created successfully!")


if __name__ == "__main__":
    main()
