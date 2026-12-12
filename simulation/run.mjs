// One random, short-lived Compose project. Never attach to a user's running demo.
import { execFileSync } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { createServer } from 'node:net';
import { once } from 'node:events';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import assert from 'node:assert/strict';

const root = fileURLToPath(new URL('../', import.meta.url));
const require = createRequire(join(root,'web/package.json'));
const { chromium, expect } = require('@playwright/test');
const [mode = '--replay', ref] = process.argv.slice(2);
assert(['--replay','--reference','--live','--e2e'].includes(mode), 'See README for valid modes');
const source = mode === '--reference' ? resolve(ref) : root;
const digest = data => createHash('sha256').update(data).digest('hex');
if (mode === '--reference') {
  // Only accept the original local RC1 as the control.
  for (const line of readFileSync(join(root, 'docs/evidence/RC1.sha256'),'utf8').trim().split('\n')) {
    const [sha, file] = line.split('  ');
    assert.equal(digest(readFileSync(join(source,file))), sha, file);
  }
}
const project = 'reconpilot' + randomBytes(7).toString('hex');
// Docker Desktop can leave a zero-port binding unpublished. Ask the OS for
// an unused loopback port and let Compose fail if another process gets it first.
const server = createServer().listen(0, '127.0.0.1');
await once(server, 'listening');
const port = String(server.address().port);
server.close();
await once(server, 'close');
const keys = Object.fromEntries(['ALEX','SAM','VIEWER','OTHER','DB'].map(k =>
  [k + '_PASSWORD', randomBytes(20).toString('hex')]));
const folder = join(root, 'runs');
mkdirSync(folder,{recursive:true});
const output = mkdtempSync(join(folder,mode.slice(2)+'-'));
const write = (name, data) => writeFileSync(join(output,name+'.json'),JSON.stringify(data,null,2)+'\n');
console.log('Synthetic simulation only. Output:', output);
function compose(...args) {
  return execFileSync('docker',['compose','--project-name',project,'--env-file','/dev/null',
    '-f',join(root,'compose.yaml'),'-f','-',...args], {
    input:JSON.stringify({services:{app:{build:{context:source}}}}),
    env:{...process.env,...keys, RECON_PORT:port}, cwd:root, encoding:'utf8',
    stdio:['pipe','pipe','inherit'],timeout:420000,maxBuffer:16*1024*1024
  }).trim();
}
function audit() {
  const sql = `SELECT coalesce(json_agg(x),'[]') FROM (
    SELECT i.category, i.object_id, i.owner, e.version, e.actor, e.state, e.reason,
      r.statement_version, r.digest, e.ordinal, o.expected, o.actual
    FROM case_events e JOIN investigations i ON i.id=e.case_id
    JOIN reports r ON r.id=e.report_id
    JOIN observations o ON o.case_id=e.case_id AND o.report_id=e.report_id AND o.ordinal=e.ordinal
    ORDER BY i.object_id, e.version) x`;
  return JSON.parse(compose('exec','-T','db','psql','-XAt','-v','ON_ERROR_STOP=1','-U','recon','-d','recon','-c',sql));
}
const fixture = name => readFileSync(join(root,'fixtures/ledgerops',name+'.json'));
let origin;
async function seed(bytes) {
  const user = 'reviewer-alex:' + keys.ALEX_PASSWORD;
  const response = await fetch(origin+'/reports',{method:'POST',redirect:'error',
    headers:{'Content-Type':'application/json',Authorization:'Basic '+Buffer.from(user).toString('base64')},
    body:bytes,signal:AbortSignal.timeout(12000)});
  assert.equal(response.status,201,'Fresh report must be accepted exactly once');
  const receipt = await response.json();
  assert.equal(receipt.digest,digest(bytes));
  return receipt.digest;
}
// Use two artificial report revisions to exercise interruptions and repeated observations.
// The original files stay untouched. These mutations are not outputs of LedgerOps.
async function interruptFixtures() {
  const data = JSON.parse(fixture('provider_ahead'));
  const issue = {...data.issues[0],object_id:'40000000-0000-4000-8000-000000000004'};
  data.issues = [{...issue,expected:3},{...issue,expected:5}];
  const original = await seed(JSON.stringify(data));
  data.statement_version = data.inputs.statement_version = 2;
  data.issues = [{...issue,expected:8}];
  await seed(JSON.stringify(data));
  await seed(fixture('later_settlement'));
  return original;
}
async function actor(browser,role,user,key) {
  const phone=role==='mobile';
  const context = await browser.newContext({baseURL:origin,viewport:phone?
    {width:390,height:844}:{width:1400,height:940},hasTouch:phone,isMobile:phone,timezoneId:'Europe/Warsaw'});
  const p = await context.newPage();
  p.setDefaultTimeout(7500);
  await p.goto('/');
  await p.getByLabel('Username').fill(user);
  await p.getByLabel('Password').fill(keys[key+'_PASSWORD']);
  await p.getByRole('button',{name:'Sign in',exact:true}).click();
  await expect(p.getByRole('heading',{name:'Missing internal entry'})).toBeVisible();
  return [role,p];
}
let browser;
try {
  compose('up','--build','--wait','--wait-timeout','120');
  const address = compose('port','app','8080');
  assert.equal(address, '127.0.0.1:' + port);
  origin='http://'+address;
  const original=await seed(fixture('provider_ahead'));
  await seed(fixture('unassigned'));
  assert.deepEqual(audit(),[]);
  if(mode==='--e2e'){
    const result=execFileSync(process.execPath,['node_modules/@playwright/test/cli.js','test'],{
      cwd:join(root,'web'),env:{...process.env,...keys,PILOT_E2E:'1',BASE_URL:origin},encoding:'utf8',timeout:210000});
    writeFileSync(join(output,'e2e.txt'),result);
    console.log(result);
  } else {
    browser=await chromium.launch();
    const pages = Object.fromEntries(await Promise.all([
      actor(browser,'mobile','reviewer-alex','ALEX'),actor(browser,'desk','reviewer-sam','SAM'),
      actor(browser,'viewer','viewer','VIEWER')]));
    write('run',{type:'synthetic',mode,chromium:browser.version(),runTime:new Date().toISOString(),
      build:compose('images','-q','app'),script:digest(readFileSync(new URL(import.meta.url)))});
    if (mode==='--live') {
      await (await import('./live.mjs')).live(pages, output);
    } else {
      const result = await (await import('./replay.mjs')).replay(pages,output,interruptFixtures);
      const rows = audit();
      const scores = (await import('./score.mjs')).score(result,rows,original);
      write('result',{synthetic:true,mode,...result,scores});
      console.table(scores.map(({check,pass})=>({check,pass})));
      if(scores.some(s=>!s.pass)) process.exitCode=1;
    }
  }
  write('audit',audit());
} catch(error) {
  if(error.stdout) console.error(error.stdout.toString().slice(-2400));
  console.error(error.message.slice(0,1200));
  process.exitCode=2;
} finally {
  try { await browser?.close(); }
  finally { compose('down','--volumes','--rmi','local','--timeout','6'); }
}
