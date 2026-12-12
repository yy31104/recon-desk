# RC3 quarantine alert drill

On 2026-12-12 a fresh local Compose project ran the application with PostgreSQL 18, Kafka 4.4.0, Prometheus 3.13.7 and Grafana 13.4.0. The drill used the [full monitoring configuration](../../compose.monitoring.yaml). Only the application and Grafana published loopback ports.

## Replay

From the repository root, use Python 3, a local Docker Engine with Compose and the images cached by the full demo. The [script](../../ops/monitoring/quarantine.py) copies the build inputs into a private temporary directory and creates a new project with fresh credentials. It runs the Prometheus rule tests, performs the live checks and removes its containers, volumes, networks and local image tag.

```sh
python3 -u ops/monitoring/quarantine.py
```

For an optional screenshot, add `--screenshot /tmp/recon-alert.png` with a new filename. This uses the existing Playwright installation in `web/node_modules` and cached headless Chromium.

## Observed behavior

| Phase | PostgreSQL and Kafka | Grafana and Prometheus |
| --- | --- | --- |
| Baseline | Empty quarantine | Scrape and DB sample up, workers enabled. Both alert panels showed 0. |
| Rejection | An incomplete synthetic JSON event produced one open `INVALID_EVENT` entry at partition 0, offset 0. A subsequent real claim reached its projection. | **Open quarantine** and **Firing alerts** both showed 1. Prometheus reported `ReconReviewQuarantined` firing. |
| Acknowledgement | Updating the exact topic, partition and offset preserved the rejected entry with an acknowledgement timestamp. | Both panels returned to 0 and the named alert disappeared. |

Grafana returned finite values for all **16 queries across 12 panels**. The record reached quarantine in 6.30 seconds. The drill confirmed the valid projection and the firing alert 13.89 seconds after starting the console producer. The alert cleared 21.08 seconds after acknowledgement. These observations include polling and the five-second sampling, scrape and evaluation cycles.

![Grafana with the RC3 quarantine alert firing](rc3/grafana.png)

The quarantine indicator is binary. One indicates at least one outstanding rejection. The script acknowledges only its own synthetic record. Use the [quarantine runbook](Quarantine.md) to investigate any other record before acknowledging it.
