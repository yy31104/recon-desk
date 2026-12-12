"""Read-only preflight of the RC1 demo on this workstation. No cloud client or external URL."""
import base64
import hashlib
import http.client
import json
import os
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MANIFEST = '1c52bc3fc6322813cc444abadd2d6568da4f4f6bdd4f331740bab3d9f0cf14d7'


def check(ok, message):
    if not ok:
        raise SystemExit(message)


def verify_inputs():
    manifest = (ROOT / 'docs/evidence/RC1.sha256').read_bytes()
    check(hashlib.sha256(manifest).hexdigest() == MANIFEST, 'Wrong J3 manifest')
    for entry in manifest.decode().splitlines():
        digest, name = entry.split('  ', 1)
        check(hashlib.sha256((ROOT / name).read_bytes()).hexdigest() == digest, f'Changed input: {name}')
    print(f'Build: {len(manifest.splitlines())} RC1 inputs verified')


def main():
    verify_inputs()
    env = ROOT / '.env'
    check(env.is_file() and not env.is_symlink() and (env.stat().st_mode & 0o077) == 0,
          'Expected private, locally generated .env. Start ./demo.sh up first.')
    endpoint = subprocess.check_output(['docker', 'context', 'inspect', '--format', '{{.Endpoints.docker.Host}}'],
                                       cwd=ROOT, text=True).strip()
    check(endpoint.startswith('unix://') and os.environ.get('DOCKER_HOST', endpoint).startswith('unix://'),
          'Use a local Docker socket')
    address = subprocess.check_output(['docker', 'compose', '-f', 'compose.yaml', 'port', 'app', '8080'],
                                      cwd=ROOT, text=True).strip()
    host, _, port = address.partition(':')
    check(host == '127.0.0.1' and port.isdigit(), 'The app must be on IPv4 loopback')
    settings = dict(line.split('=', 1) for line in env.read_text().splitlines() if '=' in line)
    accounts = {'viewer': 'VIEWER_PASSWORD', 'reviewer-other': 'OTHER_PASSWORD'}

    def get(path, user=None, expect=200):
        headers = {}
        if user:
            auth = f'{user}:{settings[accounts[user]]}'.encode()
            headers['Authorization'] = 'Basic ' + base64.b64encode(auth).decode()
        connection = http.client.HTTPConnection(host, int(port), timeout=10)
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
    print('Local readiness passed. Cloud approval, deployment, cost and managed rollback remain unverified.')


if __name__ == '__main__':
    main()
