"""Verify migration compatibility and rollback against the previous application on an isolated database."""

import argparse
import hashlib
import http.cookiejar
import json
import os
import secrets
import shutil
import socket
import subprocess
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from zipfile import ZipFile


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
RC1 = '1c52bc3fc6322813cc444abadd2d6568da4f4f6bdd4f331740bab3d9f0cf14d7'
BASE_COMMIT = '36b000923faa8842f766d045c0cec8669e2090ed'
MIGRATIONS = Path('src/main/resources/db/migration')
INDEX = HERE / 'V3__workspace_queue.sql'
BROKEN = HERE / 'broken/V3__reject_candidate.sql'
ALEX = 'reviewer-alex'
REASON = 'Missing journal entry requires investigation.'


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def copy_release(work, number=1):
    name = f'recon-desk-0.{number}.0-RC{number}'
    original_zip = ROOT / f'release/{name}.zip'
    prefix = 'recon-desk/' if number == 1 else name + '/'
    revision = BASE_COMMIT if number == 1 else '95bdc7adcd1e3404384803d9437f6a4c5accb101'
    expected_hash = RC1 if number == 1 else 'f62f1cda2ef2cd1d5bcd71c0254ae889ec9812d704ebbb0a1529098b4e09d97c'
    manifest = (HERE / f'inputs-{number}.sha256').read_bytes()
    check(sha(manifest) == expected_hash, f'Expected frozen RC{number} manifest')
    entries = manifest.decode().splitlines()
    for line in entries:
        expected, name = line.split('  ', 1)
        target = work / name
        target.parent.mkdir(parents=True, exist_ok=True)
        # A full clone contains the frozen baseline. The offline release bundles its ZIP.
        if original_zip.is_file():
            with ZipFile(original_zip) as archive:
                target.write_bytes(archive.read(prefix + name))
        else:
            target.write_bytes(subprocess.check_output(
                ['git', 'show', revision + ':' + name], cwd=ROOT))
        check(sha(target.read_bytes()) == expected, f'RC{number} input changed: {name}')
        if name in ('mvnw', 'demo.sh'):
            target.chmod(0o755)
    print(f'RC{number} manifest SHA-256 {expected_hash}, {len(entries)} verified inputs')
    if number != 1:
        return
    for path in [Path(__file__), HERE / 'gate.yaml', *sorted((work / MIGRATIONS).glob('V*.sql')), BROKEN, INDEX]:
        print(f'{path.name} SHA-256 {sha(path.read_bytes())}')


class Session:
    """Use the same form login, cookies and CSRF flow as the Angular client."""

    def __init__(self, base, user, password):
        self.base = base
        self.client = urllib.request.build_opener(
            urllib.request.ProxyHandler({}), urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
        self.get('/me', 401)
        form = urllib.parse.urlencode(dict(username=user, password=password)).encode()
        self.post('/login', form, 204)
        self.identity = self.get('/me')
        role = 'VIEWER' if user == 'viewer' else 'REVIEWER'
        check(self.identity['username'] == user and self.identity['role'] == role, 'Wrong login or role')

    def get(self, path, status=200, *, data=None, headers=None):
        request = urllib.request.Request(self.base + path, data=data, headers=headers or {})
        try:
            response = self.client.open(request, timeout=15)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            check(response.code == status, f'{request.get_method()} {path} expected {status}, got {response.code}')
            if status == 200:
                return json.load(response)

    def post(self, path, body, status=200):
        csrf = self.get('/csrf')
        headers = {csrf['headerName']: csrf['token'], 'Origin': self.base}
        if not isinstance(body, bytes):
            headers['Content-Type'] = 'application/json'
            body = json.dumps(body).encode()
        return self.get(path, status, data=body, headers=headers)


def access(base, passwords, version):
    alex = Session(base, ALEX, passwords['ALEX_PASSWORD'])
    sam = Session(base, 'reviewer-sam', passwords['SAM_PASSWORD'])
    viewer = Session(base, 'viewer', passwords['VIEWER_PASSWORD'])
    other = Session(base, 'reviewer-other', passwords['OTHER_PASSWORD'])
    workspace = alex.identity['workspace']
    check(sam.identity['workspace'] == viewer.identity['workspace'] == workspace
          and other.identity['workspace'] != workspace, 'Wrong login scope')
    queue = alex.get('/cases')
    check(len(queue['cases']) == len(queue['pending']) == 1, 'Expected one case and one pending key')
    item = queue['cases'][0]
    check(item['version'] == version and item['category'] == 'MISSING_INTERNAL', 'Unexpected case')
    path = '/cases/' + item['id']
    detail = alex.get(path)
    check(viewer.get(path) == sam.get(path) == detail, 'Read access mismatch')
    report = detail['observations'][0]['reportId']
    payload = dict(version=version, reportId=report)
    viewer.post(path + '/claim', payload, 403)
    viewer.post(path + '/decisions', dict(payload, decision='ESCALATED', reason=REASON), 403)
    viewer.post('/logout', b'', 204)
    viewer.get('/me', 401)
    for resource in (path, path + '/history', '/reports/' + report):
        other.get(resource, 404)
    check(other.get('/cases') == {'cases': [], 'pending': []}, 'Foreign queue exposed')
    check(alex.get(path) == detail, 'Denied write changed case')
    print(f'v{version} auth: anonymous 401, four fresh CSRF form logins 204 + /me roles 200, '
          'viewer writes 403/403, other case/history/report 404/404/404')
    return alex, path, payload


class Rehearsal:
    def __init__(self, work):
        self.work = work
        self.project = 'rdc1' + secrets.token_hex(8)
        self.label = 'label=com.docker.compose.project=' + self.project
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0))
            port = sock.getsockname()[1]
        self.base = f'http://127.0.0.1:{port}'
        self.env = {k: v for k, v in os.environ.items()
                    if not k.startswith('COMPOSE_') and not k.endswith('_PASSWORD') and k != 'BUILDX_BUILDER'}
        self.env.update(COMPOSE_PROJECT_NAME=self.project, RECON_PORT=str(port))
        self.tags = {key: f'{self.project}-{key}:latest' for key in ('app', 'bad', 'b')}
        self.compose = ['docker', 'compose', '-p', self.project, '-f', 'compose.yaml']

    def run(self, *args, timeout=120, expect_failure=False):
        result = subprocess.run(args, cwd=self.work, env=self.env, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, text=True, timeout=timeout)
        # Never echo application logs, environment variables or HTTP bodies into evidence.
        if (result.returncode != 0) != expect_failure:
            raise RuntimeError(f'Unexpected exit {result.returncode} from {" ".join(args[:3])}')
        return result.stdout.strip()

    def ensure_absent(self):
        for resource in ('container', 'volume', 'network'):
            check(not self.run('docker', resource, 'ls', '-aq' if resource == 'container' else '-q',
                               '--filter', self.label), f'Project {resource} still present')
        for tag in self.tags.values():
            check(not self.run('docker', 'image', 'ls', '-q', tag), 'Rehearsal image tag exists')

    def clean(self):
        if (self.work / '.env').exists():
            self.run(*self.compose, 'down', '--volumes', '--remove-orphans')
        for tag in self.tags.values():
            if self.run('docker', 'image', 'ls', '-q', tag):
                self.run('docker', 'image', 'rm', tag)
        self.ensure_absent()
        print('Cleanup verified: 0 project containers, networks, volumes or temporary image tags')

    def container(self, service):
        value = self.run(*self.compose, 'ps', '-aq', service)
        check(len(value.splitlines()) == 1, f'Expected one {service} container')
        return value

    def inspect(self, container, template):
        return self.run('docker', 'inspect', '--format', template, container)

    def sql(self, query):
        return self.run(*self.compose, 'exec', '-T', 'db', 'psql', '-XAtq', '-v', 'ON_ERROR_STOP=1',
                        '-U', 'recon', '-d', 'recon', '-c', f'BEGIN READ ONLY; {query}; COMMIT;')

    def storage(self):
        db = self.container('db')
        volume = self.inspect(db, '{{range .Mounts}}{{if eq .Destination "/var/lib/postgresql"}}{{.Name}}{{end}}{{end}}')
        check(volume == self.project + '_data', 'Unexpected database volume')
        return db, volume

    def schema(self, version):
        check(self.storage() == self.original_storage, 'Database container or volume changed')
        rows = self.sql('SELECT version,success,checksum FROM flyway_schema_history ORDER BY installed_rank')
        check([row.split('|')[:2] for row in rows.splitlines()] ==
              [[str(i), 't'] for i in range(1, version + 1)], 'Unexpected Flyway history')
        objects = self.sql("""SELECT to_regclass('public.rejected_candidate_probe') IS NULL,
                              to_regclass('public.investigations_workspace_queue') IS NOT NULL""")
        check(objects == ('t|t' if version >= 3 else 't|f'), 'Unexpected probe or queue index')
        return rows

    def identify(self, tag):
        image = self.run('docker', 'image', 'inspect', '--format', '{{.Id}}', self.tags[tag])
        label = {'app': 'A', 'bad': 'rejected V3', 'b': 'B'}[tag]
        print(f'Image {label}: {image}')
        return image

    def stage(self, tag, image, *, reject=False):
        # A candidate starts against the live rehearsal DB but has no published port.
        # Use the same startup gate for the broken and the compatible migrations.
        self.env['CANDIDATE_IMAGE'] = self.tags[tag]
        self.up('candidate', reject)
        candidate = self.container('candidate')
        check(self.inspect(candidate, '{{.Image}}') == image, 'Candidate image mismatch')
        check(self.inspect(candidate, '{{len .HostConfig.PortBindings}}') == '0', 'Candidate exposed a port')
        if reject:
            logs = self.run('docker', 'logs', candidate)
            check(self.inspect(candidate, '{{.State.ExitCode}}') != '0' and BROKEN.name in logs
                  and '22012' in logs and 'division by zero' in logs, 'Wrong failure in candidate')
        else:
            check(self.inspect(candidate, '{{.State.Health.Status}}') == 'healthy', 'Candidate not healthy')
        self.run(*self.compose, 'rm', '--stop', '--force', 'candidate')

    def up(self, service, reject=False):
        self.run(*self.compose, 'up', '--no-build', '--pull', 'never', '--no-deps', '--force-recreate',
                 '--wait', '--wait-timeout', '90', service, expect_failure=reject)

    def build(self, migration, tag):
        destination = self.work / MIGRATIONS / migration.name
        shutil.copy(migration, destination)
        self.run('docker', 'build', '--tag', self.tags[tag], '.', timeout=900)
        destination.unlink()
        return self.identify(tag)

    def exercise(self, version):
        start = time.monotonic()
        output = self.run('./demo.sh', 'up', timeout=900)
        check(all(f'{name} imported (201)' in output for name in ('provider_ahead', 'unassigned')), 'Seed failed')
        passwords = dict(line.split('=', 1) for line in (self.work / '.env').read_text().splitlines()
                         if not line.startswith('#'))
        self.original_storage = self.storage()
        baseline = self.schema(2)
        a = self.identify('app')
        original = self.container('app')
        check(self.inspect(original, '{{.Image}}') == a, 'Wrong initial image')
        check(self.sql('SELECT (SELECT count(*) FROM reports), (SELECT count(*) FROM investigations), '
                       '(SELECT count(*) FROM observations), (SELECT count(*) FROM pending_settlements)') == '2|1|1|1',
              'Unexpected seed counts')
        alex, path, payload = access(self.base, passwords, 0)
        claimed = alex.post(path + '/claim', payload)
        first_event = alex.get(path + '/history')
        check(claimed['owner'] == ALEX and claimed['state'] == 'CLAIMED' and claimed['version'] == 1
              and len(first_event) == 1, 'Missing claim')
        print(f'A: PostgreSQL {self.sql("SHOW server_version")}, fresh imports 201/201, '
              f'reports/cases/observations/pending 2/1/1/1, claim 200 v1 ({time.monotonic() - start:.2f}s)')

        start = time.monotonic()
        shutil.copy(HERE / 'gate.yaml', self.work)
        self.env.update(SERVING_IMAGE=self.tags['app'], CANDIDATE_IMAGE=self.tags['bad'])
        self.compose.extend(['-f', 'gate.yaml'])
        self.stage('bad', self.build(BROKEN, 'bad'), reject=True)
        check(self.container('app') == original and self.schema(2) == baseline
              and alex.get(path + '/history') == first_event, 'Failed migration affected serving A')
        print(f'Broken V3: no host port, startup rejected, SQLSTATE 22012, no probe table or V3 row, '
              f'original A session and claim intact ({time.monotonic() - start:.2f}s)')

        start = time.monotonic()
        if version >= 5:
            check(INDEX.read_bytes() == (ROOT / MIGRATIONS / INDEX.name).read_bytes(), 'V3 differs from rehearsal')
            directory = ROOT
            if version == 5:
                directory = self.work / 'rc2'
                copy_release(directory, 2)
            self.run('docker', 'build', '--tag', self.tags['b'], str(directory), timeout=900)
            b = self.identify('b')
        else:
            b = self.build(INDEX, 'b')
        check(b != a, 'B must be distinct from A')
        self.stage('b', b)
        upgraded = self.schema(version)
        if version >= 5:
            check(self.sql('SELECT (SELECT count(*) FROM pending_queue), (SELECT count(*) FROM review_outbox)'
                           ) == '1|1', 'V4 or V5 backfill failed')
            print('V4 backfilled one pending key and V5 backfilled the existing claim')
        check(upgraded.startswith(baseline + '\n') and self.container('app') == original
              and alex.get(path)['investigation'] == claimed, 'Live A could not read the upgraded schema')
        self.env['SERVING_IMAGE'] = self.tags['b']
        self.up('app')
        check(self.inspect(self.container('app'), '{{.Image}}') == b and self.schema(version) == upgraded, 'B mismatch')
        reviewer, same_path, decision = access(self.base, passwords, 1)
        if version >= 5:
            first_event[0]['ordinal'] = 0
            decision['ordinal'] = 0
        if version == 8:
            first_event[0]['evidenceRevision'] = None
            decision['evidenceRevision'] = 1
            inherited = reviewer.get(path)
            check(inherited['evidenceRevision'] == 1 and inherited['observations'][0]['sourceIndex'] is None
                  and self.sql('SELECT count(*) FROM review_event_quarantine') == '0',
                  'Backfill, legacy position or quarantine mismatch')
            print('V6 backfilled one observation, V7 quarantine empty, V8 legacy snapshot unknown')
        check(same_path == path and decision['reportId'] == payload['reportId']
              and reviewer.get(path)['investigation'] == claimed and reviewer.get(path + '/history') == first_event,
              'B did not inherit claim and evidence')
        reviewer.post(path + '/decisions', dict(decision, decision='ESCALATED', reason=REASON))
        detail = reviewer.get(path)
        history = reviewer.get(path + '/history')
        check(detail['investigation']['state'] == 'ESCALATED' and detail['investigation']['owner'] == ALEX
              and detail['investigation']['version'] == 2 and history[:1] == first_event and len(history) == 2
              and history[1]['reason'] == REASON and all(event['actor'] == ALEX and
              event['reportId'] == payload['reportId'] for event in history), 'Decision or history mismatch')
        query = """SELECT i.id, i.owner, i.state, i.version, e.version, e.actor, e.state, e.reason,
                          e.report_id, e.occurred_at
                   FROM investigations i JOIN case_events e ON i.id=e.case_id ORDER BY e.version"""
        audit = self.sql(query)
        check(len(audit.splitlines()) == 2, 'Expected exactly two audit rows')
        for row, event in zip(audit.splitlines(), history):
            values = row.split('|')
            check(values[:-1] == [path.split('/')[-1], ALEX, 'ESCALATED', '2', str(event['version']),
                                  ALEX, event['state'], event['reason'] or '', payload['reportId']]
                  and datetime.fromisoformat(values[-1]) == datetime.fromisoformat(event['occurredAt'].replace('Z', '+00:00')),
                  'API and SQL disagree')
        print(f'B: candidate healthy without host port, live A read v1 on V{version}, B decision 200 ESCALATED v2, '
              f'2 API events match read-only SQL ({time.monotonic() - start:.2f}s)')

        start = time.monotonic()
        self.env['SERVING_IMAGE'] = self.tags['app']
        self.up('app')
        restored = self.container('app')
        check(restored != original and self.inspect(restored, '{{.Image}}') == a, 'Rollback did not cold-start A')
        rollback, same_path, _ = access(self.base, passwords, 2)
        if version == 8:
            check(detail.pop('evidenceRevision') == 1 and detail['observations'][0].pop('sourceIndex') is None
                  and [event.pop('evidenceRevision') for event in history] == [None, 1],
                  'Evidence snapshot mismatch')
            print('V8 preserved the old claim and stored evidence revision 1 with the new decision')
        if version >= 5:
            # RC1 omits the ordinal on reads. Check it before comparing the common fields.
            check(len(detail['observations']) == 1 and detail['observations'][0].pop('ordinal') == 0
                  and [event.pop('ordinal') for event in history] == [0, 0], 'Stored ordinal mismatch')
            check(self.sql('SELECT count(*) FROM review_outbox o JOIN case_events e USING (case_id, version) '
                           'WHERE e.ordinal=0 AND o.published_at IS NULL') == '2', 'Lost outbox or ordinal')
            print('Both stored ordinals were 0, two unpublished rows retained with Kafka disabled')
        check(same_path == path and rollback.get(path) == detail and rollback.get(path + '/history') == history
              and self.schema(version) == upgraded and self.sql(query) == audit, 'Rollback mismatch')
        print(f'Cold A: original image, same DB container/volume, V{version} retained, matching common detail, '
              f'owner, decision, report and ordered audit timestamps ({time.monotonic() - start:.2f}s)')
        print('Flyway version|success|checksum on B and rollback A (one row each):\n' + upgraded)
        print('Read-only audit rows SHA-256 ' + sha(audit.encode()))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    releases = parser.add_mutually_exclusive_group()
    releases.add_argument('--rc2', action='store_true', help='Use frozen RC2 and V1–V5 as revision B')
    releases.add_argument('--current', '--rc3', action='store_true', help='Test the current application with V1–V8')
    args = parser.parse_args()
    print('Command: python3 -u ops/rehearsal/run.py' + (' --current' if args.current else ' --rc2' if args.rc2 else ''))
    print('UTC start: ' + datetime.now(timezone.utc).isoformat(timespec='seconds'))
    started = time.monotonic()
    with tempfile.TemporaryDirectory(prefix='recon-c1-') as name:
        work = Path(name)
        copy_release(work)
        task = Rehearsal(work)
        host = task.run('docker', 'context', 'inspect', '--format', '{{.Endpoints.docker.Host}}')
        check(host.startswith('unix://') and task.env.get('DOCKER_HOST', host).startswith('unix://'),
              'A local Docker socket is required')
        print('Local Docker ' + task.run('docker', 'version', '--format', '{{.Server.Version}} {{.Server.Os}}/{{.Server.Arch}}')
              + ', Compose ' + task.run('docker', 'compose', 'version', '--short'))
        task.ensure_absent()
        try:
            task.exercise(8 if args.current else 5 if args.rc2 else 3)
        finally:
            task.clean()
    print(f'PASS in {time.monotonic() - started:.2f}s including cleanup. Temporary source and credentials removed.')


if __name__ == '__main__':
    main()
