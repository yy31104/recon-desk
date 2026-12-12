# Local monitoring

The standard demo leaves Actuator HTTP endpoints and the Prometheus exporter disabled. The optional [monitoring overlay](../../compose.monitoring.yaml) enables Spring's `monitoring` profile, starts Prometheus and provisions the **Recon Desk · Operations** dashboard in Grafana. No cloud account is required.

## Start the isolated demo

Use `./demo.sh full up` for the integrated local demo. The [quick start](../../README.md#start-locally) uses a separate database, a new Compose project and a private .env.full file. Use `./demo.sh full down` when done. After one scrape interval, `python3 ops/local_readiness.py --full` checks the untouched seed, five services and real dashboard.

## Alternative overlay on a basic checkout

Run `./demo.sh up` once to create the demo credentials and seed the database. Keep the same checkout, Compose project and `RECON_PORT`. Applying the overlay recreates the app and ends existing browser sessions.

```sh
export GRAFANA_PASSWORD="$(openssl rand -hex 24)"
recon_monitor() { docker compose -f compose.yaml -f compose.monitoring.yaml "$@"; }
recon_monitor up --build -d --wait
```

For Kafka, add `-f compose.events.yaml` before `"$@"` in the function and use that same file list throughout. By default Kafka workers are off. Both variants record committed reviews in PostgreSQL.

Open [Grafana](http://127.0.0.1:13000/d/recon-desk) as `operator` with the generated `GRAFANA_PASSWORD`. Set `GRAFANA_PORT` before startup to choose another loopback port. Grafana may take a few seconds to initialize. Keep the password in the current shell while running the example. It is an initial admin password, so changing the environment alone will not rotate an existing Grafana database.

Prometheus scrapes `app-metrics:9091/actuator/prometheus` every five seconds on an internal Docker network. Neither port 9091 nor Prometheus port 9090 is published. Only Grafana's loopback UI and the original app are published. Treat Docker access as privileged. Use synthetic data on this local setup.

![Provisioned operations dashboard during a broker outage](../../ops/monitoring/recon-dashboard.png)

## Read the signals

HTTP charts show requests by status and a rolling one-minute p95 estimated from duration buckets. Requests include demo health checks. Hikari shows active connections, pool limit and requests waiting for a connection.

The review sampler makes one aggregate query every five seconds. Counts span all workspaces. No reviewer, case or report identifiers are added as metric labels. If **DB sample** turns red, the previous event values are stale. **Kafka workers** shows whether workers were configured to start. Confirm progress using the delivery chart.

| Metric | Interpretation |
| --- | --- |
| `recon_outbox_pending` | Unpublished rows including reviews made while Kafka is off |
| `recon_outbox_oldest_seconds` | Age of the oldest pending event, zero for an empty queue |
| `recon_outbox_retrying` | Pending events with at least one failed publish attempt |
| `recon_consumer_unprojected` | Published versions newer than the latest projection of their case. This measures application progress independently of Kafka offsets. |
| `recon_consumer_quarantine_open` | One if any rejected record still needs review. See the [response procedure](Quarantine.md). |

Prometheus evaluates [seven local rules](../../ops/monitoring/prometheus/alerts.yml) every five seconds. The dashboard counts firing alerts. Inspect names and summaries with the command below. No external notifications are configured.

```sh
recon_monitor exec -T prometheus wget -qO- http://127.0.0.1:9090/api/v1/alerts
```

| Alert | Condition | First check |
| --- | --- | --- |
| ReconScrapeDown | Failed scrape for 15 s | App logs and management listener |
| ReconHttpErrors | Estimated 5xx increase above two in two minutes | HTTP status chart and app logs |
| ReconPoolWaiting | Connections requested but unavailable for 30 s | Pool limit and database activity |
| ReconSampleFailed | Failed review sample for 15 s | Database connectivity and V5 migration |
| ReconOutboxDelayed | Oldest pending event above 60 s | Kafka and publisher retries |
| ReconProjectionDelayed | Published backlog remains nonempty for one minute | Consumer and projection writes |

The last two rules require both `recon_events_enabled == 1` and `recon_sample_up == 1`. A continuously busy projection queue can trigger the last rule even while it progresses. The thresholds are local demo settings.

## RC3 verification

A separate [live drill](AlertDrill.md) confirmed 16 working queries across 12 Grafana panels. An invalid Kafka record triggered the new alert. After an operator acknowledged it, the alert cleared and the quarantine entry remained available for inspection.

## RC2 verification history

```sh
./mvnw -Dtest=MonitoringTest test
recon_monitor exec -T prometheus promtool check config /etc/prometheus/prometheus.yml
recon_monitor exec -T -w /etc/prometheus prometheus promtool test rules rules.test.yml
```

On 2026-12-12 an isolated Compose project ran PostgreSQL 18, Prometheus 3.13.7 and Grafana 13.4.0. Two Testcontainers tests passed. They cover default-off behavior, separate listener access, and PostgreSQL state changes for retries, publication and projection. Promtool passed the configuration check and synthetic tests for all six alerts, recovery and disabled-worker suppression.

* Authenticated requests on the application port returned 200 for `/me` and `/cases`, and 404 for `/actuator/prometheus`. The internal scrape returned all six review gauges. Stopping only the isolated app triggered `ReconScrapeDown`. Restarting it cleared the alert.
* Chromium rendered all 11 dashboard panels. All 15 PromQL queries returned data through Grafana. With Kafka stopped, importing `provider_ahead` returned 201 and claiming its case returned 200. The dashboard showed one pending event, one retrying and zero awaiting projection.
* `ReconOutboxDelayed` was firing at an oldest age of 71.5 seconds. After broker restart and retry, PostgreSQL contained one published row and one projection. Pending, retrying, oldest age and unprojected counts returned to zero. The active alert list was empty.

To reproduce the delivery check on a disposable demo with the Kafka overlay, run `recon_monitor stop kafka`, claim an open case, wait at least 75 seconds and inspect the alerts. Run `recon_monitor start kafka` and watch the delivery chart. Allow for publisher backoff up to 64 seconds plus broker startup and scrape time.

## Stop

The following stops this Compose project while retaining database volumes. Prometheus uses 24-hour retention. Treat dashboard state and metrics as disposable.

```sh
recon_monitor down
unset GRAFANA_PASSWORD
```

Use `./demo.sh up` to return to the standard demo.
