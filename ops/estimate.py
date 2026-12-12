"""Offline estimate in USD for the assumptions and public rates in docs/evidence/C1.md."""
from argparse import ArgumentParser
from decimal import Decimal as D, ROUND_HALF_UP


def estimate(hours, requests, active_seconds, backup_gib, reads, log_gib, internet_gib, vpc_gib, scans):
    # The Europe egress provision is kept in every scenario. No US allowance is assumed.
    base = {
        "SQL shared compute": hours * D("0.0105"),
        "SQL 10 GiB SSD": hours * 10 * D("0.000232877"),
        "SQL backup": hours * backup_gib * D("0.000109589"),
        "Outbound to Europe": internet_gib * D("0.12"),
        "Cross-zone provision": vpc_gib * D("0.01"),
        "Paid image scans": scans * D("0.26"),
    }
    shared = {
        "Service CPU": active_seconds * D("0.000024"),
        "Service RAM": active_seconds * D("0.0000025"),
        "Service requests": requests * D("0.40") / 1_000_000,
        "Migration CPU": 2 * 90 * D("0.000018"),
        "Migration RAM": 2 * 90 * D("0.000002"),
        "Registry storage": hours * D("0.4") * D("0.000136986"),
        "Active secret versions": hours * 6 * D("0.000082192"),
        "Secret access": reads * D("0.03") / 10_000,
    }
    logs = log_gib * D("0.50")
    covered = sum(base.values())
    shared_spent = covered + sum(shared.values())
    return {
        **base, **shared, "Ordinary log storage": logs,
        "TOTAL with allowances": covered,
        "TOTAL shared spent": shared_spent,
        "TOTAL all spent": shared_spent + logs,
    }


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--scans", type=int, default=0, help="Paid first scans in each period")
    args = parser.parse_args()
    if args.scans < 0:
        parser.error("Provide a non-negative number of scans")
    a = estimate(4, 200, 300, 0, 50, D(".01"), D(".02"), D(".01"), args.scans)
    b = estimate(730, 2000, 1800, 1, 500, D(".1"), D(".2"), D(".1"), args.scans)
    print("Belgium, 2026-12-12 rate snapshot, USD before tax. See C1.md for exclusions.")
    print(f"{'Gross items / scenarios':<27} {'A (4 h)':>13} {'B (730 h)':>13}")
    for key in a:
        values = [value.quantize(D("0.00000001"), rounding=ROUND_HALF_UP) for value in (a[key], b[key])]
        print(f"{key:<27} {values[0]:>13f} {values[1]:>13f}")


if __name__ == "__main__":
    main()
