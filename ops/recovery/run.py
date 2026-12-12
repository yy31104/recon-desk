"""Rehearse a logical PostgreSQL restore using two disposable local Compose projects."""

import json
import os
import secrets
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import urllib.request
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.dont_write_bytecode = True
sys.path.insert(0, str(ROOT))
from ops.rehearsal.run import ALEX, REASON, Rehearsal, Session, check, sha

FIXTURES = ROOT / 'fixtures/ledgerops'
RESTORE = ('pg_restore', '--single-transaction', '--exit-on-error', '--no-owner', '--no-acl',
           '-U', 'recon', '-d', 'recon')


@contextmanager
def project(work, image=None):
    """Keep the original Compose database definition, never the checkout's .env or volumes."""
    work.mkdir()
    site = Rehearsal(work)
    site.env.pop('BUILDKIT_HOST', None)
    host = site.run('docker', 'context', 'inspect', '--format', '{{.Endpoints.docker.Host}}')
    check(host.startswith('unix://') and site.env.get('DOCKER_HOST', host).startswith('unix://'),
          'A local Docker socket is required')
    source = image is None
    image = image or site.tags['app']
    site.tags = {'app': image} if source else {}
    site.ensure_absent()
    for kind in ('volume', 'network'):
        check(not site.run('docker', kind, 'ls', '-q', '--filter', 'name=' + site.project),
              f'Refusing to reuse an existing {kind}')
    print(f'{work.name} project {site.project} checked empty')
    for name in ('ALEX', 'SAM', 'OTHER', 'VIEWER', 'DB'):
        site.env[name + '_PASSWORD'] = secrets.token_hex(18)
    site.env.update(RECON_PORT='0', RECOVERY_IMAGE=image, WORKERS='true' if source else 'false')
    shutil.copy(ROOT / 'compose.yaml', work)
    if source:
        shutil.copy(ROOT / 'compose.events.yaml', work)
        site.compose.extend(['-f', 'compose.events.yaml'])
    (work / 'recovery.yaml').write_text("""services:
  app:
    image: ${RECOVERY_IMAGE}
    environment:
      RECON_EVENTS_ENABLED: ${WORKERS}
""")
    site.compose.extend(['-f', 'recovery.yaml'])
    (work / '.env').touch()  # The shared cleanup helper uses this as its project marker.
    try:
        if source:
            site.run('docker', 'build', '--tag', image, str(ROOT), timeout=900)
            print('Source and target image ' + site.run('docker', 'image', 'inspect', '--format', '{{.Id}}', image))
        yield site
    finally:
        site.clean()


def start_database(site, *extra):
    site.run(*site.compose, 'up', '--no-build', '--wait', '--wait-timeout', '180', 'db', *extra, timeout=240)
    db, volume = site.storage()
    check(site.inspect(db, '{{len .HostConfig.PortBindings}}') == '0', 'Database port published')
    version = site.sql('SHOW server_version')
    check(version.startswith('18.'), 'Expected PostgreSQL 18')
    cluster = site.sql('SELECT system_identifier FROM pg_control_system()')
    print(f'PostgreSQL {version}, DB {db[:12]}, volume {volume}, cluster {cluster}')
    return db, volume, cluster


def login(site, user=ALEX, key='ALEX'):
    return Session(site.base, user, site.env[key + '_PASSWORD'])


def start_app(site):
    site.up('app')
    app = site.container('app')
    binding, = json.loads(site.inspect(app, '{{json (index .NetworkSettings.Ports "8080/tcp")}}'))
    check(binding['HostIp'] == '127.0.0.1', 'Application must use a loopback port')
    site.base = 'http://127.0.0.1:' + binding['HostPort']
    expected = site.run('docker', 'image', 'inspect', '--format', '{{.Id}}', site.env['RECOVERY_IMAGE'])
    check(site.inspect(app, '{{.Image}}') == expected, 'Unexpected application image')
    return login(site)


def fixture(name):
    raw = (FIXTURES / (name + '.json')).read_bytes()
    check(sha(raw) + '  ' + name + '.json' in (FIXTURES / 'SHA256SUMS').read_text().splitlines(),
          'Unexpected fixture bytes')
    return raw


def upload(user, name):
    raw = fixture(name)
    csrf = user.get('/csrf')
    request = urllib.request.Request(user.base + '/reports', data=raw, headers={
        csrf['headerName']: csrf['token'], 'Origin': user.base, 'Content-Type': 'application/json'})
    with user.client.open(request, timeout=15) as result:
        check(result.code == 201, f'Expected fresh import of {name}')
        receipt = json.load(result)
    check(receipt['digest'] == sha(raw) and not receipt['replay'], 'Wrong import digest')
    return receipt['id']


def seed(source):
    alex = start_app(source)
    reports = {name: upload(alex, name) for name in ('provider_ahead', 'unassigned')}
    item, = alex.get('/cases')['cases']
    path = '/cases/' + item['id']
    payload = dict(reportId=reports['provider_ahead'], ordinal=0)
    alex.post(path + '/claim', dict(payload, version=0))
    # One deliberately incomplete synthetic event exercises quarantine on the isolated broker.
    source.run(*source.compose, 'exec', '-T', 'kafka', 'sh', '-ec',
               "echo '{}' | /opt/kafka/bin/kafka-console-producer.sh "
               "--bootstrap-server kafka:9092 --topic recon.review.v1", timeout=60)
    deadline = time.monotonic() + 90
    while source.sql("""SELECT count(*) FROM review_outbox o JOIN review_projection p USING (case_id, version)
                        WHERE o.version=1 AND o.published_at IS NOT NULL AND p.state='CLAIMED'
                        AND EXISTS (SELECT FROM review_event_quarantine WHERE reason='INVALID_EVENT'
                                    AND acknowledged_at IS NULL)""") != '1':
        check(time.monotonic() < deadline, 'Timed out waiting for claim projection or quarantine')
        time.sleep(1)
    # Freeze delivery after a genuine Kafka round trip. Leave the second event due for publication.
    source.env['WORKERS'] = 'false'
    alex = start_app(source)
    revision = alex.get(path)['evidenceRevision']
    alex.post(path + '/decisions', dict(payload, version=1, evidenceRevision=revision,
                                       decision='ESCALATED', reason=REASON))
    print(f'Case {item["id"]} claimed, projected via Kafka and escalated with workers paused')
    return reports


def verify_http(site, reports):
    alex = login(site)
    viewer = login(site, 'viewer', 'VIEWER')
    other = login(site, 'reviewer-other', 'OTHER')
    check(alex.identity['workspace'] == viewer.identity['workspace'] != other.identity['workspace'],
          'Workspace mapping changed')
    queue = alex.get('/cases')
    item, = queue['cases']
    pending, = queue['pending']
    check(item['version'] == 2 and item['state'] == 'ESCALATED' and item['owner'] == ALEX, 'Wrong owner or state')
    check(pending['reportId'] == reports['unassigned'] and
          [pending['providerKey']] == json.loads(fixture('unassigned'))['unsettled_provider_keys'], 'Wrong pending key')
    path = '/cases/' + item['id']
    detail, history = alex.get(path), alex.get(path + '/history')
    obs, = detail['observations']
    check(detail['investigation'] == item and detail['evidenceRevision'] == 1
          and obs['sourceIndex'] == 0 and obs['reportId'] == reports['provider_ahead']
          and obs['ordinal'] == 0 and obs['digest'] == sha(fixture('provider_ahead')), 'Wrong evidence selection')
    issue, = json.loads(fixture('provider_ahead'))['issues']
    check(all(obs[key] == issue[key] for key in ('expected', 'actual', 'refs')), 'Evidence payload differs')
    check([(e['version'], e['state'], e['reason']) for e in history] ==
          [(1, 'CLAIMED', None), (2, 'ESCALATED', REASON)] and
          all(e['actor'] == ALEX and e['reportId'] == obs['reportId'] and e['ordinal'] == 0
              and e['evidenceRevision'] == 1 and e['occurredAt'] for e in history), 'Unexpected audit trail')
    check(viewer.get(path) == detail, 'Viewer detail differs')
    viewer.post(path + '/claim', dict(version=0, reportId=obs['reportId'], ordinal=0), 403)
    foreign = other.get('/cases')
    check(foreign['cases'] == foreign['pending'] == [], 'Foreign queue not empty')
    other.get(path, 404)
    other.get(path + '/history', 404)
    for name, report in reports.items():
        resource = '/reports/' + report
        other.get(resource, 404)
        with alex.client.open(site.base + resource, timeout=15) as result:
            check(result.read() == fixture(name), f'Raw report changed for {name}')
    return queue, detail, history


def database_state(site):
    # Tiny synthetic dataset only. Include new tables and every column, even on empty tables.
    tables = site.sql("SELECT tablename FROM pg_tables WHERE schemaname='public' ORDER BY 1").splitlines()
    if not tables:
        return {}
    check(all(name.isidentifier() for name in tables), 'Unexpected table name')
    fields = [f"""'{name}', (SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)), '[]')
                         FROM public."{name}" t)""" for name in tables]
    return json.loads(site.sql('SELECT jsonb_build_object(' + ','.join(fields) + ')'))


def verify_writes(alex, target, source):
    """Prove restored triggers and independent storage after the byte-for-byte read checks."""
    report = upload(alex, 'later_settlement')
    timing, = [item for item in alex.get('/cases')['cases'] if item['category'] == 'TIMING_ONLY']
    path = '/cases/' + timing['id']
    check(alex.get(path)['evidenceRevision'] == 1, 'Evidence ordering did not advance')
    alex.post(path + '/claim', dict(reportId=report, ordinal=0, version=0))
    event, = alex.get(path + '/history')
    check(event['reportId'] == report and event['evidenceRevision'] == 1 and
          target.sql('SELECT count(*) FROM review_outbox WHERE published_at IS NULL') == '2',
          'Restored audit or outbox trigger did not advance')
    login(source).get('/reports/' + report, 404)
    print('Target-only import and claim wrote new evidence, audit and pending outbox rows')


def postgres(site, *args, data=None, expect_failure=False):
    # Keep binary archive bytes separate from Docker and PostgreSQL diagnostics.
    result = subprocess.run([*site.compose, 'exec', '-T', 'db', *args], input=data, capture_output=True,
                            timeout=120, cwd=site.work, env=site.env)
    if expect_failure:
        check(result.returncode != 0 and b'pg_restore: error:' in result.stderr,
              'Expected PostgreSQL to reject the damaged backup')
    else:
        check(result.returncode == 0, f'{args[0]} failed with status {result.returncode}')
    return result.stdout


def restore(target, data, digest):
    if sha(data) != digest:
        raise ValueError('Backup checksum mismatch')
    check(database_state(target) == {}, 'Refusing to overwrite an existing database')
    postgres(target, *RESTORE, data=data)


def exercise(source, target, work):
    original = start_database(source, 'kafka')
    reports = seed(source)
    before = verify_http(source, reports)
    expected = database_state(source)
    check({row['id']: row['digest'] for row in expected['reports']} ==
          {report: sha(fixture(name)) for name, report in reports.items()}, 'Stored report digests changed')
    history = sorted(expected['flyway_schema_history'], key=lambda row: row['installed_rank'])
    scripts = {path.name for path in (ROOT / 'src/main/resources/db/migration').glob('V*__*.sql')}
    check({row['script'] for row in history if row['success']} == scripts and len(history) == len(scripts),
          'Incomplete Flyway history')
    print(f'Flyway V{history[-1]["version"]}, {len(expected)} public tables, '
          f'SHA-256 {sha(json.dumps(expected, sort_keys=True).encode())}')
    first, second = sorted(expected['review_outbox'], key=lambda row: row['version'])
    projection, = expected['review_projection']
    check(first['published_at'] and not second['published_at'] and projection['version'] == first['version'] == 1
          and second['version'] == 2 and projection['state'] == 'CLAIMED', 'Expected mixed delivery state')
    rejected, = expected['review_event_quarantine']
    check(rejected['reason'] == 'INVALID_EVENT' and rejected['acknowledged_at'] is None, 'Missing quarantine row')

    start = time.monotonic()
    data = postgres(source, 'pg_dump', '-Fc', '-U', 'recon', '-d', 'recon')
    digest = sha(data)
    archive = work / 'snapshot.dump'
    archive.write_bytes(data)
    print(f'pg_dump {len(data)} bytes in {time.monotonic() - start:.2f}s, SHA-256 {digest}')
    late = upload(login(source), 'same_day')
    source_after = database_state(source)
    check(len(source_after['reports']) == 3, 'Expected one source-only commit after the dump')

    start = time.monotonic()
    destination = start_database(target)
    check(all(a != b for a, b in zip(original, destination)) and not database_state(target),
          'New database must have independent empty storage')
    provisioned = time.monotonic()
    damaged = archive.read_bytes()[:-1024]
    try:
        restore(target, damaged, digest)
    except ValueError:
        pass
    else:
        raise RuntimeError('Checksum accepted a truncated archive')
    # Exercise pg_restore itself with our own truncated bytes, independent of the digest guard.
    postgres(target, *RESTORE, data=damaged, expect_failure=True)
    check(not database_state(target), 'Damaged archive left partial tables')
    print('Truncated archive refused by SHA-256 and pg_restore, target still empty')

    valid = time.monotonic()
    restore(target, archive.read_bytes(), digest)
    restored = time.monotonic()
    check(database_state(target) == expected, 'Stored rows differ before application startup')
    alex = start_app(target)
    check(verify_http(target, reports) == before, 'Restored case, queue, evidence or history differs')
    alex.get('/reports/' + late, 404)
    check(database_state(target) == expected, 'Restored rows changed after application startup')
    ready = time.monotonic()
    print(f'Target provision {provisioned-start:.2f}s, negative controls {valid-provisioned:.2f}s, '
          f'restore {restored-valid:.2f}s, startup and validation {ready-restored:.2f}s, '
          f'target total {ready-start:.2f}s')
    print('Both reports byte-identical with matching digests, pending key intact, same owner and audit. '
          'Viewer 403 and foreign 404 checks passed.')
    print('Claim published and projected, decision pending, one open INVALID_EVENT quarantine row restored')
    verify_writes(alex, target, source)
    check(source.storage() == original[:2] and database_state(source) == source_after and
          verify_http(source, reports) == before, 'Source storage, case or rows changed during recovery')
    check(login(source).get('/reports/' + late) == json.loads(fixture('same_day')), 'Source-only commit missing')
    print('Source online and unchanged, post-dump report present only on source')


def interrupted(signum, frame):
    raise SystemExit(128 + signum)


def main():
    signal.signal(signal.SIGTERM, interrupted)
    os.umask(0o077)
    start = time.monotonic()
    print('python3 -u ops/recovery/run.py at ' + datetime.now(timezone.utc).isoformat(timespec='seconds'))
    with tempfile.TemporaryDirectory(prefix='recon-recovery-') as name:
        work = Path(name)
        with project(work / 'source') as source, project(work / 'target', source.tags['app']) as target:
            exercise(source, target, work)
    print(f'PASS in {time.monotonic() - start:.2f}s including build and cleanup. Temporary archive removed.')


if __name__ == '__main__':
    main()
