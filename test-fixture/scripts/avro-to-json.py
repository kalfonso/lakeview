#!/usr/bin/env python3
"""Read an Avro file from S3 and output as JSON."""

import sys
import json
import subprocess
import tempfile
import os

import fastavro


def main():
    if len(sys.argv) < 2:
        print("Usage: avro-to-json.py <s3://path/to/file.avro>", file=sys.stderr)
        sys.exit(1)

    s3_path = sys.argv[1]

    # Download from S3 to temp file
    with tempfile.NamedTemporaryFile(suffix=".avro", delete=False) as tmp:
        tmp_path = tmp.name

    try:
        env = os.environ.copy()
        env["AWS_ACCESS_KEY_ID"] = "test"
        env["AWS_SECRET_ACCESS_KEY"] = "test"

        result = subprocess.run(
            ["aws", "--endpoint-url=http://localhost:4566", "s3", "cp", s3_path, tmp_path],
            capture_output=True,
            env=env,
        )

        if result.returncode != 0:
            print(f"Error downloading {s3_path}: {result.stderr.decode()}", file=sys.stderr)
            sys.exit(1)

        # Read Avro and convert to JSON
        with open(tmp_path, "rb") as f:
            reader = fastavro.reader(f)
            records = list(reader)

        # Output as JSON
        print(json.dumps(records, indent=2, default=str))

    finally:
        if os.path.exists(tmp_path):
            os.unlink(tmp_path)


if __name__ == "__main__":
    main()
