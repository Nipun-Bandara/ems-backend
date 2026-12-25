#!/usr/bin/env python3
"""Tell recruitment-service which existing users may refer candidates.

New queues miss user.verified events published before they existed, so run this once at
rollout, and again after banning or deactivating someone (no event reports that yet).
Reads identity and employee APIs through the gateway; never a database.
Needs a SYSTEM_ADMIN bearer token in RECRUITMENT_BACKFILL_TOKEN (never printed).
Without --apply the snapshot is only printed.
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

    def call(path, method="GET", payload=None, allow_missing=False):
        request = Request(args.gateway.rstrip("/") + "/api/" + path,
                          data=None if payload is None else json.dumps(payload).encode(),
                          headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"},
                          method=method)
        try:
            with urlopen(request, timeout=30) as response:
                body = response.read()
                return json.loads(body) if body else None
        except HTTPError as error:
            if allow_missing and error.code == 404:
                return None
            raise SystemExit(f"{method} /api/{path.split('?')[0]} failed (HTTP {error.code}); nothing further imported.") from None

    def pages(path, key):
        page = 0
        while True:
            data = call(f"{path}{'&' if '?' in path else '?'}page={page}&limit=100")
            yield from data[key]
            if not data["hasNext"]:
                break
            page += 1

    # Taken before reading, so a change made during the export has a newer version and wins.
    as_of = datetime.now(timezone.utc).isoformat()
    users = {u["userId"]: u for assigned in ["true", "false"] for u in pages(f"users?assigned={assigned}", "users")}
    referrers = []
    for user_id, user in users.items():
        profile = call(f"employees/{user_id}", allow_missing=True)
        referrers.append({"userId": user_id,
                          "active": profile is not None and profile["status"] == "ACTIVE" and not user["isBanned"]})
    if not args.apply:
        print(json.dumps({"asOf": as_of, "referrers": referrers}, indent=2))
        return
    for offset in range(0, len(referrers), 1000):
        call("recruitment/admin/referrers", "PUT", {"asOf": as_of, "referrers": referrers[offset:offset + 1000]})
    print(f"Imported {len(referrers)} referrers as of {as_of} ({sum(r['active'] for r in referrers)} active).")


if __name__ == "__main__":
    main()
