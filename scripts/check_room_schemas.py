#!/usr/bin/env python3
"""Check generated Room exports and their version history in the local checkout."""

from pathlib import Path
import json
import re
import subprocess

ROOT = Path(__file__).resolve().parents[1]
SCHEMAS = ROOT / "schemas/com.farmeraccounts.data.local.db.AppDatabase"
DATABASE = ROOT / "app/src/main/java/com/farmeraccounts/data/local/db/AppDatabase.kt"


def main() -> None:
    source = DATABASE.read_text(encoding="utf-8")
    match = re.search(r"@Database\s*\([\s\S]*?\bversion\s*=\s*(\d+)\s*,", source)
    if match is None:
        raise SystemExit("Could not identify Room schema version")
    version = int(match.group(1))
    actual = {int(path.stem) for path in SCHEMAS.glob("*.json") if path.stem.isdigit()}
    required = set(range(1, version + 1))
    if actual != required:
        raise SystemExit(f"Schema versions differ: expected {sorted(required)}, found {sorted(actual)}")
    for number in sorted(required):
        schema = json.loads((SCHEMAS / f"{number}.json").read_text(encoding="utf-8"))
        if schema.get("database", {}).get("version") != number:
            raise SystemExit(f"Room schema {number} has an incorrect embedded version")
    # Run after Gradle: KSP must not alter a checked-in export or create an
    # untracked export. This checks the CI checkout, not the developer's work.
    result = subprocess.run(
        ["git", "status", "--porcelain", "--untracked-files=all", "--", str(SCHEMAS.relative_to(ROOT))],
        cwd=ROOT, check=True, capture_output=True, text=True,
    )
    if result.stdout:
        raise SystemExit(f"Room schema exports differ from the checkout:\n{result.stdout}")
    print(f"Room exports 1–{version} are present and match the checkout")


if __name__ == "__main__":
    main()
