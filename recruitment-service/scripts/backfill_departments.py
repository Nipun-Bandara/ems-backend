#!/usr/bin/env python3
"""Copy org-service departments into recruitment-service through the gateway.

Needs a SYSTEM_ADMIN bearer token in RECRUITMENT_BACKFILL_TOKEN (never printed).
Without --apply the snapshot is only printed. No source database is accessed.
"""
import argparse
from datetime import datetime, timezone
import json
import os
from urllib.error import HTTPError
from urllib.request import Request, urlopen


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gateway", default="http://localhost:8080")
    parser.add_argument("--apply", action="store_true", help="Import the snapshot")
    args = parser.parse_args()
    token = os.environ["RECRUITMENT_BACKFILL_TOKEN"]

    def call(path, method="GET", payload=None):
        request = Request(args.gateway.rstrip("/") + "/api/" + path,
                          data=None if payload is None else json.dumps(payload).encode(),
                          headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"},
                          method=method)
        try:
            with urlopen(request, timeout=30) as response:
                body = response.read()
                return json.loads(body) if body else None
        except HTTPError as error:
            raise SystemExit(f"{method} /api/{path} failed (HTTP {error.code}); nothing was imported.") from None

    # Taken before reading, so any change made during the export has a newer version and wins.
    as_of = datetime.now(timezone.utc).isoformat()
    snapshot = {"asOf": as_of,
                "departments": [{"departmentId": d["departmentId"], "name": d["departmentName"]}
                                for d in call("departments")]}
    if not args.apply:
        print(json.dumps(snapshot, indent=2))
        return
    call("recruitment/admin/departments", "PUT", snapshot)
    print(f"Imported {len(snapshot['departments'])} departments as of {as_of}.")


if __name__ == "__main__":
    main()
