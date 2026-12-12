# LedgerOps synthetic match reports

These four files preserve the exact stdout bytes of `python -m ledgerops.recon_cli match`, including the final newline. The [upstream CLI](https://github.com/yy31104/ledgerops/blob/d9ac0fdd436b77a209ccc41a04f89e95861c17f1/src/ledgerops/recon_cli.py) prints the report at the root for `match`. Its separate `read` command wraps the report in `result` alongside run and reader metadata.

Source — [LedgerOps v1.3.1](https://github.com/yy31104/ledgerops/tree/v1.3.1), © 2026 Yi Yang, [MIT license](https://github.com/yy31104/ledgerops/blob/d9ac0fdd436b77a209ccc41a04f89e95861c17f1/LICENSE). The annotated tag `6f1dbae1d2f2be421f41789e93a1f6f8f959599a` points to commit `d9ac0fdd436b77a209ccc41a04f89e95861c17f1`. See the [reconciliation guide](https://github.com/yy31104/ledgerops/blob/d9ac0fdd436b77a209ccc41a04f89e95861c17f1/docs/RECONCILIATION.md), [report constructor](https://github.com/yy31104/ledgerops/blob/d9ac0fdd436b77a209ccc41a04f89e95861c17f1/src/ledgerops/reconciliation/__init__.py) and [scenario test](https://github.com/yy31104/ledgerops/blob/d9ac0fdd436b77a209ccc41a04f89e95861c17f1/tests/integration/test_settlement_reconciliation.py).

## Capture on 2026-12-12 (Europe/Warsaw)

All four upstream tests passed using Python 3.12.13, uv 0.11.14, pytest 9.1.1 and the [pinned disposable PostgreSQL 18.6 container](https://github.com/yy31104/ledgerops/blob/d9ac0fdd436b77a209ccc41a04f89e95861c17f1/tests/conftest.py). Each test used a fresh synthetic database and a separate local HTTP provider simulator backed by SQLite. The scenarios reuse identifiers across independent test runs. They do not form a payment history.

| Report | Warsaw business date | CLI exit | Reconciled | Settlement complete | Observed findings | Bytes |
| --- | --- | ---: | --- | --- | --- | ---: |
| [same_day](same_day.json) | 2026-12-12 | 0 | Yes | Yes | No issues, one matched key | 3795 |
| [provider_ahead](provider_ahead.json) | 2026-12-12 | 1 | No | Yes | One `MISSING_INTERNAL` for the journal count | 4072 |
| [later_settlement](later_settlement.json) | 2026-12-13 | 1 | No | Yes | One `TIMING_ONLY` for the settlement window | 4206 |
| [unassigned](unassigned.json) | 2026-12-12 | 1 | No | No | Empty `issues` and `groups`, one matched key still unsettled | 3422 |

All have `report_version=1`, `status=COMPLETE` and `usable=true`. Exit 1 indicates usable differences or pending work. Exit 2 indicates unusable input and has no captured example here. The test explicitly sets `dirty=True` on export and passes `--dirty` to the matcher. Both recorded flags therefore remain true even though the checkout was clean.

## Verify the saved bytes

From the Recon Desk root, run `(cd fixtures/ledgerops && shasum -a 256 -c SHA256SUMS)`. These four hashes cover the saved reports. The nested `inputs.inputs` hashes refer to the upstream export manifest, ledger data and provider statement, which are outside this fixture set.

## Reproduce the scenarios

Use Git, uv, Python 3.12 and a local Docker daemon. Run this from the Recon Desk root. It creates a separate checkout and fresh outputs in a temporary directory, leaving the saved files untouched.

```sh
(
  set -eu
  capture="$PWD/fixtures/ledgerops/capture.py"
  work="$(mktemp -d)"
  git clone --depth 1 --branch v1.3.1 --single-branch https://github.com/yy31104/ledgerops.git "$work/source"
  cd "$work/source"
  test "$(git rev-parse HEAD)" = "d9ac0fdd436b77a209ccc41a04f89e95861c17f1"
  export UV_CACHE_DIR="$work/cache"
  uv run --frozen --python 3.12 python "$capture" "$work/reports"
  cd "$work/reports"
  shasum -a 256 -c SHA256SUMS
  pwd
)
```

[capture.py](capture.py) observes the real subprocess calls without editing the checkout. The upstream test runs the equivalent of the command below using its temporary export, signed statement and key file. It checks the exit code and the parsed result against the Python matcher. The capture script writes stdout only after all four tests pass. No keys, exports or provider stores are included here.

```sh
python -m ledgerops.recon_cli match \
  --ledger-export "$export_dir" --statement "$statement_file" \
  --namespace 00000000-0000-4000-8000-000000000100 --keys-file "$keys_file" \
  --code-revision d9ac0fdd436b77a209ccc41a04f89e95861c17f1 --dirty
```

Compare the outcomes above on a fresh run. The test generates new UUIDs and timestamps, so business dates, byte lengths and digests can change.
