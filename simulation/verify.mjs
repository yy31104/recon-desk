// Recompute the acceptance checks from the newest completed local replay.
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import assert from 'node:assert/strict';
import { score } from './score.mjs';

const root = fileURLToPath(new URL('../', import.meta.url));
const runs = join(root, 'runs');
const directory = process.argv[2] ? resolve(process.argv[2]) : existsSync(runs) && readdirSync(runs)
  .filter(name => name.startsWith('replay-')).map(name => join(runs, name))
  .sort((a,b) => statSync(b).mtimeMs - statSync(a).mtimeMs)[0];
assert(directory, 'Run node simulation/run.mjs --replay first');
const json = name => JSON.parse(readFileSync(join(directory, name + '.json'), 'utf8'));
const digest = name => createHash('sha256').update(readFileSync(join(root, name))).digest('hex');
const original = digest('fixtures/ledgerops/provider_ahead.json');
const replay = json('result');
const audit = json('audit');
assert.equal(json('run').script, digest('simulation/run.mjs'));
assert.equal(replay.synthetic, true);
assert.equal(replay.mode, '--replay');
assert.equal(replay.steps.length, 27);
const scores = score(replay, audit, original);
assert.deepEqual(scores, replay.scores);
assert.equal(scores.filter(s => s.pass).length, 10);
console.log('Verified 27 replay actions and 10 checks. Saved journal counts:', audit.map(r => r.expected));
