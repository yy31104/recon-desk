"""Verify the RC3 quarantine alert through a disposable local Kafka and Grafana stack."""

import argparse
import base64
import json
import math
import os
import secrets
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.dont_write_bytecode = True
sys.path.insert(0, str(ROOT))
from ops.rehearsal.run import ALEX, Rehearsal, Session, check

ALERT = 'ReconReviewQuarantined'
PROXY = '/api/datasources/proxy/uid/recon-metrics/api/v1/'


def prepare(work):
    site = Rehearsal(work)
    site.env.pop('BUILDKIT_HOST', None)
    host = site.run('docker', 'context', 'inspect', '--format', '{{.Endpoints.docker.Host}}')
    check(host.startswith('unix://') and site.env.get('DOCKER_HOST', host).startswith('unix://'),
          'A local Docker socket is required')
    site.tags = {'app': site.tags['app']}
    site.ensure_absent()
    for resource in ('volume', 'network'):
        check(not site.run('docker', resource, 'ls', '-q', '--filter', 'name=' + site.project),
              f'Refusing to reuse a {resource}')
    print(f'Isolated local project {site.project} checked empty')
    files = ['compose.yaml', 'compose.events.yaml', 'compose.monitoring.yaml', 'Dockerfile', '.dockerignore',
             '.mvn', 'mvnw', 'pom.xml', 'src/main', 'web/src', 'web/angular.json', 'web/package.json',
             'web/package-lock.json', 'web/tsconfig*.json', 'ops/monitoring/grafana', 'ops/monitoring/prometheus',
             'fixtures/ledgerops/provider_ahead.json']
    for pattern in files:
        for original in ROOT.glob(pattern):
            dest = work / original.relative_to(ROOT)
            dest.parent.mkdir(parents=True, exist_ok=True)
            (shutil.copytree if original.is_dir() else shutil.copy)(original, dest)
    site.compose.extend(['-f', 'compose.events.yaml', '-f', 'compose.monitoring.yaml'])
    for name in ('ALEX', 'SAM', 'OTHER', 'VIEWER', 'DB', 'GRAFANA'):
        site.env[name + '_PASSWORD'] = secrets.token_hex(18)
    site.env.update(RECON_PORT='0', GRAFANA_PORT='0')
    (work / '.env').touch()  # Shared cleanup marker. Credentials stay in the temporary environment.
    return site


def loopback(site, service, port):
    bindings = json.loads(site.inspect(site.container(service), '{{json .HostConfig.PortBindings}}'))
    check(list(bindings) == [port], f'Unexpected published ports on {service}')
    ports = json.loads(site.inspect(site.container(service), '{{json .NetworkSettings.Ports}}'))
    binding, = ports[port]
    check(binding['HostIp'] == '127.0.0.1', f'Expected loopback binding on {service}')
    return 'http://127.0.0.1:' + binding['HostPort']


def await_result(label, probe, timeout=90):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            value = probe()
            if value:
                return value
        except urllib.error.HTTPError as error:
            if error.code not in (404, 502, 503):
                raise
        except (urllib.error.URLError, ConnectionError, TimeoutError):
            pass
        time.sleep(1)
    raise RuntimeError(f'Timed out waiting for {label}')


class Grafana:
    def __init__(self, base, password):
        self.base = base
        self.client = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        self.auth = 'Basic ' + base64.b64encode(('operator:' + password).encode()).decode()
        page = await_result('dashboard provisioning', lambda: self.get('/api/dashboards/uid/recon-desk'))
        self.url = page['meta']['url']
        self.panels = {p['title']: [t['expr'] for t in p['targets']] for p in page['dashboard']['panels']}

    def get(self, path):
        request = urllib.request.Request(self.base + path, headers={'Authorization': self.auth})
        with self.client.open(request, timeout=20) as response:
            return json.load(response)

    def query(self, expr):
        response = self.get(PROXY + 'query?' + urllib.parse.urlencode({'query': expr}))
        check(response['status'] == 'success', 'Grafana datasource query failed')
        return [float(row['value'][1]) for row in response['data']['result']]

    def phase(self, open_entry):
        def probe():
            for panel in ('App scrape', 'DB sample', 'Kafka workers', 'Open quarantine', 'Firing alerts'):
                expected = open_entry if panel in ('Open quarantine', 'Firing alerts') else 1
                if self.query(self.panels[panel][0]) != [expected]:
                    return False
            alerts = self.get(PROXY + 'alerts')['data']['alerts']
            active = [row['state'] for row in alerts if row['labels']['alertname'] == ALERT]
            return active == (['firing'] if open_entry else [])

        await_result('healthy scrape and alert state', probe)
        print(f'Grafana open quarantine={open_entry}, firing alerts={open_entry}, {ALERT} '
              + ('firing' if open_entry else 'inactive'))

    def verify_queries(self):
        queries = [expr for panel in self.panels.values() for expr in panel]
        check(len(self.panels) == 12 and len(queries) == 16, 'Expected the RC3 dashboard')
        for expr in queries:
            values = self.query(expr)
            check(values and all(math.isfinite(value) for value in values), f'No finite data for {expr}')
        print('Grafana returned data for all 16 queries across 12 provisioned panels')


def capture(site, grafana):
    # Use the existing web test installation. No package or browser download.
    script = r"""
const { chromium } = require('playwright');
(async () => {
  const { BASE, PAGE, OUTPUT, PASSWORD } = process.env;
  const browser = await chromium.launch({args: ['--disable-background-networking']});
  try {
    const page = await browser.newPage({viewport: {width: 1690, height: 1080}, timezoneId: 'UTC'});
    await page.route('**/*', route => new URL(route.request().url()).origin === BASE
      ? route.continue() : route.abort());
    await page.goto(BASE + '/login');
    await page.locator('input[name=user]').fill('operator');
    await page.locator('input[name=password]').fill(PASSWORD);
    await page.locator('button[type=submit]').click();
    await page.waitForURL(url => !url.pathname.startsWith('/login'));
    await page.goto(BASE + PAGE + '?from=now-1m&to=now');
    await page.waitForFunction(() => {
      const body = document.body.innerText;
      return /Open quarantine\s+1/.test(body) && /Firing alerts\s+1/.test(body)
        && body.includes('Awaiting projection') && body.includes('Retrying')
        && body.includes('Waiting') && body.includes('p95') && !body.includes('No data');
    });
    await page.evaluate(() => document.fonts.ready);
    await page.screenshot({path: OUTPUT, animations: 'disabled', fullPage: true});
  } finally { await browser.close(); }
})().catch(() => { process.exitCode = 1; });
"""
    env = dict(os.environ, BASE=grafana.base, PAGE=grafana.url, OUTPUT=str(site.work / 'dashboard.png'),
               PASSWORD=site.env['GRAFANA_PASSWORD'])
    result = subprocess.run(['node', '-e', script], cwd=ROOT / 'web', env=env, capture_output=True, timeout=100)
    check(result.returncode == 0, 'Chromium did not capture the alerted dashboard. Check cached web tooling.')


def exercise(site, screenshot):
    site.run('docker', 'build', '--pull=false', '--tag', site.tags['app'], '.', timeout=900)
    site.run(*site.compose, 'up', '--no-build', '--pull', 'never', '--wait', '--wait-timeout', '180', timeout=240)
    print('Fresh PostgreSQL volume ' + site.storage()[1])
    for service in ('db', 'kafka', 'prometheus'):
        check(site.inspect(site.container(service), '{{len .HostConfig.PortBindings}}') == '0',
              f'Unexpected publication on {service}')
    site.base = loopback(site, 'app', '8080/tcp')
    grafana = Grafana(loopback(site, 'grafana', '3000/tcp'), site.env['GRAFANA_PASSWORD'])
    site.run(*site.compose, 'exec', '-T', '-w', '/etc/prometheus', 'prometheus',
             'promtool', 'test', 'rules', 'rules.test.yml')
    check(site.sql('SELECT count(*) FROM review_event_quarantine') == '0', 'Expected fresh quarantine')
    grafana.phase(0)
    started = time.monotonic()
    site.run(*site.compose, 'exec', '-T', 'kafka', 'sh', '-ec',
             "echo '{}' | /opt/kafka/bin/kafka-console-producer.sh "
             "--bootstrap-server kafka:9092 --topic recon.review.v1", timeout=60)
    query = """SELECT partition_id, record_offset FROM review_event_quarantine
               WHERE topic='recon.review.v1' AND reason='INVALID_EVENT' AND acknowledged_at IS NULL"""
    row = await_result('one rejected record', lambda: site.sql(query))
    partition, offset = map(int, row.split('|'))
    print(f'INVALID_EVENT at partition {partition}, offset {offset} after {time.monotonic()-started:.2f}s')

    # A subsequent legitimate claim must still reach the projection.
    alex = Session(site.base, ALEX, site.env['ALEX_PASSWORD'])
    alex.post('/reports', json.loads((site.work / 'fixtures/ledgerops/provider_ahead.json').read_bytes()), 201)
    item, = alex.get('/cases')['cases']
    path = '/cases/' + item['id']
    obs, = alex.get(path)['observations']
    alex.post(path + '/claim', dict(reportId=obs['reportId'], ordinal=obs['ordinal'], version=0))
    await_result('subsequent valid projection', lambda: site.sql(
        "SELECT count(*) FROM review_projection WHERE version=1 AND state='CLAIMED'") == '1')
    grafana.phase(1)
    print(f'Valid claim projected and alert observed after {time.monotonic()-started:.2f}s')
    grafana.verify_queries()
    if screenshot:
        capture(site, grafana)

    # Acknowledge only the synthetic row observed above, preserving its rejection metadata.
    changed = site.run(*site.compose, 'exec', '-T', 'db', 'psql', '-XAtq', '-v', 'ON_ERROR_STOP=1',
                       '-U', 'recon', '-d', 'recon', '-c', f"""
        UPDATE review_event_quarantine SET acknowledged_at=clock_timestamp()
        WHERE topic='recon.review.v1' AND partition_id={partition} AND record_offset={offset}
          AND reason='INVALID_EVENT' AND acknowledged_at IS NULL RETURNING partition_id, record_offset""")
    check(changed == row, 'Did not acknowledge exactly the observed row')
    acknowledged = time.monotonic()
    grafana.phase(0)
    check(site.sql(query.replace('IS NULL', 'IS NOT NULL')) == row, 'Quarantine record missing')
    print(f'Alert cleared {time.monotonic()-acknowledged:.2f}s after acknowledgement, record retained')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--screenshot', type=Path, help='Save an alerted dashboard to a new PNG file')
    options = parser.parse_args()
    output = options.screenshot
    if output:
        check(output.suffix.lower() == '.png' and not output.exists(), 'Choose a new PNG file')
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    with tempfile.TemporaryDirectory(prefix='recon-alert-') as name:
        site = prepare(Path(name))
        try:
            exercise(site, output)
        finally:
            site.clean()
        if output:
            output.parent.mkdir(parents=True, exist_ok=True)
            with output.open('xb') as file:
                file.write((site.work / 'dashboard.png').read_bytes())
    print('PASS')


if __name__ == '__main__':
    main()
