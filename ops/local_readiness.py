"""Read-only preflight of a freshly seeded local RC3 demo. No cloud client or external URL."""
import argparse
import base64
import hashlib
import http.client
import json
import os
import subprocess
import urllib.parse
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MANIFEST = '2f71f49e8c8014aa1069e6315e27507e296e6b8f5ee36e29be631efe4c971f17'


def check(ok, message):
    if not ok:
        raise SystemExit(message)


def verify_inputs():
    manifest = (ROOT / 'docs/evidence/RC3.sha256').read_bytes()
    check(hashlib.sha256(manifest).hexdigest() == MANIFEST, 'Wrong RC3 manifest')
    for entry in manifest.decode().splitlines():
        digest, name = entry.split('  ', 1)
        check(hashlib.sha256((ROOT / name).read_bytes()).hexdigest() == digest, f'Changed input: {name}')
    print(f'Build: {len(manifest.splitlines())} RC3 inputs verified')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--full', action='store_true', help='Check the separate Kafka and monitoring stack')
    args = parser.parse_args()
    verify_inputs()
    env = ROOT / ('.env.full' if args.full else '.env')
    check(env.is_file() and not env.is_symlink() and (env.stat().st_mode & 0o077) == 0,
          f'Expected private, locally generated {env.name}. Start the selected demo first.')
    endpoint = subprocess.check_output(['docker', 'context', 'inspect', '--format', '{{.Endpoints.docker.Host}}'],
                                       cwd=ROOT, text=True).strip()
    check(endpoint.startswith('unix://') and os.environ.get('DOCKER_HOST', endpoint).startswith('unix://'),
          'Use a local Docker socket')
    settings = dict(line.split('=', 1) for line in env.read_text().splitlines() if '=' in line)
    compose = ['docker', 'compose', '--env-file', env.name, '-f', 'compose.yaml']
    if args.full:
        compose += ['-p', settings['COMPOSE_PROJECT_NAME'], '-f', 'compose.events.yaml', '-f', 'compose.monitoring.yaml']

    def compose_read(*command):
        return subprocess.check_output([*compose, *command], cwd=ROOT, text=True).strip()

    def local_port(service, container_port):
        address = compose_read('port', service, container_port)
        host, _, number = address.partition(':')
        check(host == '127.0.0.1' and number.isdigit(), 'Expected IPv4 loopback')
        return int(number)

    port = local_port('app', '8080')
    accounts = {'viewer': 'VIEWER_PASSWORD', 'reviewer-other': 'OTHER_PASSWORD'}

    def get(path, user=None, expect=200, target=port):
        headers = {}
        if user:
            auth = f'{user}:{settings[accounts[user]]}'.encode()
            headers['Authorization'] = 'Basic ' + base64.b64encode(auth).decode()
        connection = http.client.HTTPConnection('127.0.0.1', target, timeout=10)
        try:
            connection.request('GET', path, headers=headers)
            response = connection.getresponse()
            check(response.status == expect, f'Unexpected HTTP {response.status}, expected {expect}')
            return response.read()
        finally:
            connection.close()

    check(b'Recon Desk' in get('/'), 'Missing Angular index')
    get('/me', expect=401)
    workspaces = set()
    for user, role in [('viewer', 'VIEWER'), ('reviewer-other', 'REVIEWER')]:
        identity = json.loads(get('/me', user))
        check(identity['username'] == user and identity['role'] == role, 'Identity or role mismatch')
        workspaces.add(identity['workspace'])
    check(len(workspaces) == 2, 'Expected two workspaces')
    queue = json.loads(get('/cases', 'viewer'))
    check(len(queue['cases']) == len(queue['pending']) == 1, 'Expected one case and one pending key')
    case = queue['cases'][0]
    check(case['category'] == 'MISSING_INTERNAL', 'Unexpected review case')
    check(case['state'] == 'OPEN' and case['version'] == 0 and case.get('owner') is None,
          'The case has already been used. Start an isolated fresh demo to repeat the exercise.')
    path = '/cases/' + case['id']
    detail = json.loads(get(path, 'viewer'))
    events = json.loads(get(path + '/history', 'viewer'))
    check(detail['investigation'] == case and len(detail['observations']) == 1 and events == [],
          'Expected one observation and no prior actions')
    check(detail['observations'][0].get('ordinal') == 0, 'Expected RC3 observation identity')
    check(detail['observations'][0].get('sourceIndex') == 0 and detail.get('evidenceRevision') == 1,
          'Expected the original issue position and first evidence revision')
    check(json.loads(get('/cases', 'reviewer-other')) == {'cases': [], 'pending': []}, 'Unexpected isolated queue')
    for endpoint in (path, path + '/history'):
        get(endpoint, 'reviewer-other', 404)
    for scenario, item in [('provider_ahead', detail['observations'][0]), ('unassigned', queue['pending'][0])]:
        source = '/reports/' + item['reportId']
        get(source, 'reviewer-other', 404)
        check(get(source, 'viewer') == (ROOT / 'fixtures' / 'ledgerops' / (scenario + '.json')).read_bytes(),
              'Source bytes differ from the original capture')
    print('Local HTTP: index 200, anonymous identity 401, viewer reads 200, foreign details and sources 404')
    print(f"Seed: one {case['state']} v{case['version']}, {len(events)} events, one pending key, two exact source matches")
    if args.full:
        get('/actuator/prometheus', 'viewer', 404)
        running = set(compose_read('ps', '--services', '--status', 'running').splitlines())
        check(running == {'db', 'app', 'kafka', 'prometheus', 'grafana'}, 'Expected five running services')
        accounts['operator'] = 'GRAFANA_PASSWORD'
        dashboard = json.loads(get('/api/dashboards/uid/recon-desk', 'operator', target=local_port('grafana', '3000')))
        check(len(dashboard['dashboard']['panels']) == 12, 'Grafana dashboard missing')
        check(any(panel['title'] == 'Open quarantine' for panel in dashboard['dashboard']['panels']),
              'Missing quarantine status')
        for metric in ('up{job="recon-desk"}', 'recon_events_enabled', 'recon_sample_up', 'recon_consumer_quarantine_open'):
            query = 'http://localhost:9090/api/v1/query?query=' + urllib.parse.quote(metric)
            rows = json.loads(compose_read('exec', '-T', 'prometheus', 'wget', '-qO-', query))['data']['result']
            check(len(rows) == 1 and float(rows[0]['value'][1]) == (0 if metric.endswith('quarantine_open') else 1),
                  f'Check failed: {metric}')
        print('Stack: five services running, authenticated Grafana dashboard with 12 panels, scrape and sampler up, quarantine clear')
    print('Local readiness passed. Cloud approval, deployment, cost and managed rollback remain unverified.')


if __name__ == '__main__':
    main()
