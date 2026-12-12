"""Run from a disposable, unmodified LedgerOps v1.3.1 checkout with uv run."""

import hashlib
import subprocess
import sys
import tempfile
from pathlib import Path

import pytest

REVISION = "d9ac0fdd436b77a209ccc41a04f89e95861c17f1"
TEST = "tests/integration/test_settlement_reconciliation.py"
SCENARIOS = {"same_day", "provider_ahead", "later_settlement", "unassigned"}
reports = {}


@pytest.fixture(autouse=True)
def capture_stdout(monkeypatch, scenario):
    """Keep the original CLI bytes and exit code. All processes still run normally."""
    run = subprocess.run

    def record(args, *pos, **kwargs):
        result = run(args, *pos, **kwargs)
        if args[1:4] == ["-m", "ledgerops.recon_cli", "match"]:
            if scenario in reports:
                pytest.fail(f"Multiple match invocations for {scenario}")
            reports[scenario] = (result.stdout, result.returncode)
        return result

    monkeypatch.setattr(subprocess, "run", record)


if __name__ == "__main__":
    destination = Path(sys.argv[1]).resolve()
    if subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip() != REVISION:
        sys.exit("Wrong LedgerOps revision")
    if subprocess.check_output(["git", "status", "--porcelain"]) or destination.exists():
        sys.exit("Use a clean checkout and a new output directory")

    with tempfile.TemporaryDirectory() as work:
        status = pytest.main(
            [TEST, "-v", f"--basetemp={work}/runs"], plugins=[sys.modules[__name__]]
        )
    if status != 0 or reports.keys() != SCENARIOS:
        sys.exit("Expected four successful upstream tests with one match each")

    destination.mkdir()
    with (destination / "SHA256SUMS").open("x", encoding="ascii") as sums:
        for scenario, (raw, code) in sorted(reports.items()):
            name = f"{scenario}.json"
            (destination / name).write_bytes(raw)
            print(f"{hashlib.sha256(raw).hexdigest()}  {name}", file=sums)
            print(f"{name}  match exit {code}  {len(raw)} bytes")
