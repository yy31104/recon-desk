import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { parseEnv } from 'node:util';
import { expect, test, type Page } from '@playwright/test';

const credentials = {
  'reviewer-alex': 'ALEX_PASSWORD',
  'reviewer-sam': 'SAM_PASSWORD',
  'reviewer-other': 'OTHER_PASSWORD',
  viewer: 'VIEWER_PASSWORD',
};

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true });
const reasonField = (page: Page) => page.getByLabel('Decision reason');

async function read(page: Page, path: string) {
  const response = await page.request.get(path);
  expect(response.status(), path).toBe(200);
  return response.json();
}

async function signIn(page: Page, username: keyof typeof credentials) {
  const key = credentials[username];
  const file = resolve(test.info().config.rootDir, '../../.env');
  const password = process.env.PILOT_E2E === '1' ? process.env[key] : parseEnv(readFileSync(file, 'utf8'))[key];
  if (!password) throw new Error('Missing local credential ' + key);
  await page.goto('/');
  await page.getByLabel('Username').fill(username);
  await page.getByLabel('Password').fill(password);
  const [response, identity] = await Promise.all([
    page.waitForResponse('**/login'),
    page.waitForResponse('**/me'),
    button(page, 'Sign in').click(),
  ]);
  expect(response.status()).toBe(204);
  expect(identity.status()).toBe(200);
  expect((await read(page, '/me')).username).toBe(username);
}

async function submit(page: Page, name: string, path: string, status: number, body: object) {
  const [response] = await Promise.all([
    page.waitForResponse(r => r.request().method() === 'POST' && new URL(r.url()).pathname === path),
    button(page, name).click(),
  ]);
  expect(response.status(), name).toBe(status);
  expect(response.request().postDataJSON()).toEqual(body);
}

async function refreshAfterConflict(page: Page, draft: string, state: string) {
  await expect(page.getByRole('alert')).toContainText(/changed/i);
  await expect(page.getByRole('alert')).toBeFocused();
  await expect(reasonField(page)).toHaveValue(draft);
  await button(page, 'Refresh case').click();
  await expect(page.getByTestId('case-state')).toHaveText(state);
  await expect(page.getByTestId('case-owner')).toContainText('reviewer-alex');
  await expect(reasonField(page)).toHaveValue(draft);
  await expect(reasonField(page)).not.toBeEditable();
  await expect(button(page, 'Record decision')).toHaveCount(0);
}

test('anonymous requests are rejected and a separate workspace has an empty queue', async ({ page }) => {
  expect((await page.request.get('/cases')).status()).toBe(401);
  await signIn(page, 'reviewer-other');
  await expect(page.getByText('No review cases')).toBeVisible();
  await expect(page.getByTestId('case-row')).toHaveCount(0);
  expect(await read(page, '/cases')).toEqual({ cases: [], pending: [] });
});

test('a failed queue read can be retried from the keyboard', async ({ page }) => {
  const gate = Promise.withResolvers<void>();
  await page.route('**/cases', async route => {
    await gate.promise;
    await route.abort('failed');
  }, { times: 1 });
  try {
    await signIn(page, 'viewer');
    await expect(page.getByRole('status').filter({ hasText: /loading/i })).toBeVisible();
  } finally {
    gate.resolve();
  }
  await expect(page.getByText('Connection lost')).toBeVisible();
  const retry = button(page, 'Retry');
  await retry.focus();
  await expect(retry).toBeFocused();
  await page.keyboard.press('Enter');
  await expect(page.getByTestId('case-row')).toHaveCount(1);
  await expect(page.getByTestId('case-state')).toBeVisible();
});

test('a viewer can follow both evidence links but cannot change the case', async ({ page }) => {
  await signIn(page, 'viewer');
  const { cases, pending } = await read(page, '/cases');
  expect(cases).toHaveLength(1);
  expect(pending).toHaveLength(1);
  const path = '/cases/' + cases[0].id;
  const before = await read(page, path);
  const { reportId, ordinal } = before.observations[0];
  await expect(page.getByTestId('source')).toHaveAttribute('href', '/reports/' + reportId);
  const source = await read(page, '/reports/' + reportId);
  expect(source.issues[0]).toMatchObject({ category: 'MISSING_INTERNAL', expected: 1, actual: 0 });
  await expect(page.getByTestId('expected')).toHaveText('1');
  await expect(page.getByTestId('actual')).toHaveText('0');

  const panel = page.getByTestId('pending');
  const pendingPath = '/reports/' + pending[0].reportId;
  await expect(panel).toContainText(/pending settlement/i);
  await expect(panel.getByRole('link')).toHaveAttribute('href', pendingPath);
  expect(await read(page, pendingPath)).toMatchObject({
    issues: [], unsettled_provider_keys: [pending[0].providerKey], settlement_complete: false, reconciled: false,
  });

  await expect(button(page, 'Claim case')).toHaveCount(0);
  await expect(button(page, 'Record decision')).toHaveCount(0);
  const { headerName, token } = await read(page, '/csrf');
  const headers = { [headerName]: token };
  const data = { version: cases[0].version, reportId, ordinal };
  const claim = await page.request.post(path + '/claim', { headers, data });
  const decision = await page.request.post(path + '/decisions', {
    headers, data: { ...data, decision: 'RESOLVED', reason: 'Viewer must be denied.' },
  });
  expect([claim.status(), decision.status()]).toEqual([403, 403]);
  expect(await read(page, path)).toEqual(before);
  expect(await read(page, path + '/history')).toEqual([]);
  // The same CSRF token succeeds for a write this role is allowed to perform.
  expect((await page.request.post('/logout', { headers })).status()).toBe(204);
  expect((await page.request.get('/me')).status()).toBe(401);
});

test('two reviewers see conflicts, keep drafts and verify the committed history', async ({ browser, page: alex, baseURL }) => {
  const samContext = await browser.newContext({ baseURL });
  try {
    const sam = await samContext.newPage();
    await Promise.all([signIn(alex, 'reviewer-alex'), signIn(sam, 'reviewer-sam')]);
    for (const page of [alex, sam]) {
      await expect(page.getByTestId('case-row')).toHaveCount(1);
      await expect(page.getByTestId('case-state')).toHaveText('Open');
    }
    const { cases } = await read(alex, '/cases');
    const path = '/cases/' + cases[0].id;
    const { reportId, ordinal } = (await read(alex, path)).observations[0];
    expect(ordinal).toBe(0);
    const claim = { reportId, ordinal, version: 0 };
    const draft = 'Check the provider statement before deciding.';
    await reasonField(sam).fill(draft);
    await submit(alex, 'Claim case', path + '/claim', 200, claim);
    await expect(alex.getByTestId('case-state')).toHaveText('Claimed');
    await submit(sam, 'Claim case', path + '/claim', 409, claim);
    await refreshAfterConflict(sam, draft, 'Claimed');

    // A second tab in the owner's session also holds version 1 while Alex decides.
    const stale = await alex.context().newPage();
    await stale.goto('/');
    await expect(stale.getByTestId('case-state')).toHaveText('Claimed');
    const otherDraft = 'Review the posting time.';
    await reasonField(stale).fill(otherDraft);
    await expect(stale.getByRole('radio', { checked: true })).toHaveCount(0);
    await expect(button(stale, 'Record decision')).toBeDisabled();
    await stale.getByRole('radio', { name: 'Resolve' }).check();
    const versions: number[] = [];
    stale.on('request', request => {
      if (request.method() === 'POST' && new URL(request.url()).pathname === path + '/decisions') {
        versions.push(request.postDataJSON().version);
      }
    });

    const reason = 'Provider reports a payout but the journal entry is missing.';
    await alex.getByRole('radio', { name: 'Escalate' }).check();
    await reasonField(alex).fill(reason);
    await submit(alex, 'Record decision', path + '/decisions', 200,
      { reportId, ordinal, version: 1, evidenceRevision: 1, decision: 'ESCALATED', reason });
    await expect(alex.getByTestId('case-state')).toHaveText('Escalated');
    await submit(stale, 'Record decision', path + '/decisions', 409,
      { reportId, ordinal, version: 1, evidenceRevision: 1, decision: 'RESOLVED', reason: otherDraft });
    await refreshAfterConflict(stale, otherDraft, 'Escalated');

    await alex.reload();
    await expect(alex.getByTestId('case-state')).toHaveText('Escalated');
    await expect(alex.getByTestId('case-owner')).toContainText('reviewer-alex');
    const history = alex.getByTestId('history');
    await expect(history.getByRole('listitem')).toHaveCount(2);
    await expect(history.getByRole('listitem')).toContainText([
      'Claimed by reviewer-alex', 'Escalated by reviewer-alex',
    ]);
    await expect(history).toContainText(reason);
    await expect(history.getByText('Evidence row 1', { exact: false })).toHaveCount(2);
    expect((await read(sam, path)).investigation).toMatchObject({
      state: 'ESCALATED', version: 2, owner: 'reviewer-alex',
    });
    const author = { actor: 'reviewer-alex', reportId, ordinal };
    expect(await read(sam, path + '/history')).toEqual([
      expect.objectContaining({ ...author, version: 1, state: 'CLAIMED', reason: null }),
      expect.objectContaining({ ...author, version: 2, state: 'ESCALATED', reason }),
    ]);
    expect(versions, 'Stale decisions must never retry on refresh').toEqual([1]);
  } finally {
    await samContext.close();
  }
});

test('independent queue pages preserve the selected draft across imports', async ({ page }) => {
  await signIn(page, 'reviewer-other');
  await expect(page.getByText('No review cases')).toBeVisible();
  const { workspace } = await read(page, '/me');
  // Work only in the second, otherwise empty workspace on this disposable stack.
  const fixture = (name: string) => JSON.parse(readFileSync(
    resolve(test.info().config.rootDir, '../../fixtures/ledgerops/' + name + '.json'), 'utf8')
    .replaceAll('10000000-0000-4000-8000-000000000001', workspace));
  const pending = fixture('unassigned');
  const issue = fixture('provider_ahead').issues[0];
  const keys = Array.from({ length: 27 }, (_, n) =>
    pending.unsettled_provider_keys[0].slice(0, -8) + String(10000000 + n));
  const data = {
    ...pending, matched_provider_keys: keys, unsettled_provider_keys: keys,
    issues: keys.map((object_id, expected) => ({ ...issue, object_id, expected })),
  };
  const { headerName, token } = await read(page, '/csrf');
  const upload = async (data: object) => {
    const response = await page.request.post('/reports', { headers: { [headerName]: token }, data });
    expect(response.status()).toBe(201);
  };
  await upload(data);
  await page.reload();
  const rows = page.getByTestId('case-row');
  const links = page.getByTestId('pending').getByRole('link');
  await expect(rows).toHaveCount(25);
  await expect(links).toHaveCount(25);
  const draft = 'Keep this reasoning on its original evidence.';
  await reasonField(page).fill(draft);
  const initial = await page.getByTestId('expected').textContent();
  await button(page, 'Next pending items').click();
  await expect(links).toHaveCount(2);
  await expect(links.first()).toHaveAttribute('title', keys[25]);
  await expect(reasonField(page)).toHaveValue(draft);
  await button(page, 'Next cases').click();
  await expect(rows).toHaveCount(2);
  await expect(links).toHaveCount(2);
  await expect(reasonField(page)).toHaveValue('');
  await expect(button(page, 'Next cases')).toBeDisabled();
  await button(page, 'Previous cases').click();
  await expect(rows).toHaveCount(25);
  await expect(reasonField(page)).toHaveValue(draft);
  await expect(links).toHaveCount(2);
  await page.setViewportSize({ width: 390, height: 844 });
  await button(page, 'Previous pending items').press('Enter');
  await expect(links).toHaveCount(25);
  await expect(links.first()).toHaveAttribute('title', keys[0]);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await upload({ ...data, issues: data.issues.map(x => ({ ...x, object_id: 'second-' + x.object_id })) });
  await button(page, 'Refresh queue').click();
  await expect(page.getByText(/moved this case/)).toBeVisible();
  await expect(page.getByTestId('expected')).toHaveText(initial!);
  await expect(reasonField(page)).toHaveValue(draft);
  await button(page, 'Back to newest').click();
  await expect(reasonField(page)).toHaveValue('');
});

test('a late import blocks the decision and keeps off-page evidence and notes intact', async ({ browser, page, baseURL }) => {
  const other = await browser.newContext({ baseURL });
  try {
    const importer = await other.newPage();
    await signIn(importer, 'reviewer-alex');
    const { headerName, token } = await read(importer, '/csrf');
    const fixture = JSON.parse(readFileSync(
      resolve(test.info().config.rootDir, '../../fixtures/ledgerops/provider_ahead.json'), 'utf8'));
    const issue = { ...fixture.issues[0], object_id: 'late-evidence' };
    const upload = async (version: number, counts: number[]) => {
      const data = { ...fixture, statement_version: version, inputs: { ...fixture.inputs, statement_version: version },
        issues: counts.map(expected => ({ ...issue, expected })) };
      const response = await importer.request.post('/reports', { headers: { [headerName]: token }, data });
      expect(response.status()).toBe(201);
      return (await response.json()).id;
    };
    const reportId = await upload(1, Array.from({ length: 30 }, (_, i) => i + 1));
    await page.setViewportSize({ width: 390, height: 844 });
    await signIn(page, 'reviewer-sam');
    const path = '/cases/' + (await read(page, '/cases')).cases[0].id;
    // Identity is available before the three queue/history/detail reads finish.
    await expect(page.getByTestId('source')).toHaveAttribute('href', '/reports/' + reportId, { timeout: 15_000 });
    const select = page.getByRole('combobox');
    const expected = page.getByTestId('expected');
    await expect(select.locator('option')).toHaveCount(25);
    await page.getByRole('radio', { name: 'Resolve' }).check();
    await button(page, 'Next evidence').press('Enter');
    await expect(expected).toHaveText('26');
    await expect(select.locator('option')).toHaveCount(5);
    await select.selectOption({ index: 4 });
    await expect(expected).toHaveText('30');
    await page.getByText('Report provenance').click();
    await expect(page.getByText('issues[29]', { exact: true })).toBeVisible();
    const reason = 'Investigate the last row of the first statement.';
    await reasonField(page).fill(reason);
    await page.getByRole('radio', { name: 'Escalate' }).check();
    const evidence = { reportId, ordinal: 29 };
    await submit(page, 'Claim case', path + '/claim', 200, { ...evidence, version: 0 });
    await expect(page.getByText(/Pinned from another page/)).toBeVisible();
    const decision = { ...evidence, version: 1, decision: 'ESCALATED', reason };
    await upload(2, [77]);
    await submit(page, 'Record decision', path + '/decisions', 409, { ...decision, evidenceRevision: 30 });
    await expect(page.getByRole('alert')).toBeFocused();
    expect(await read(page, path + '/history')).toHaveLength(1);
    await button(page, 'Refresh case').click();
    await expect(page.getByText(/Evidence changed/)).toBeVisible();
    await expect(reasonField(page)).toHaveValue(reason);
    await expect(expected).toHaveText('30');
    await expect(button(page, 'Record decision')).toBeDisabled();
    await expect(page.getByRole('radio', { checked: true })).toHaveCount(0);
    await button(page, 'View latest evidence').click();
    await expect(expected).toHaveText('77');
    await expect(reasonField(page)).toHaveValue('');
    await select.selectOption({ index: 1 });
    await expect(expected).toHaveText('1');
    await expect(page.getByRole('radio', { checked: true })).toHaveCount(0);
    await button(page, 'View evidence for v1').click();
    await expect(expected).toHaveText('30');
    await expect(reasonField(page)).toHaveValue(reason);
    await page.getByRole('radio', { name: 'Escalate' }).check();
    await submit(page, 'Record decision', path + '/decisions', 200, { ...decision, evidenceRevision: 31 });
    await expect(page.getByTestId('case-state')).toHaveText('Escalated');
    await upload(3, [88]);
    await page.reload();
    await expect(page.getByText(/New evidence arrived after the decision/)).toBeVisible();
    await expect(expected).toHaveText('30');
    await expect(select.locator('option')).toHaveCount(26);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    expect(await read(page, path + '/history')).toEqual([
      expect.objectContaining({ ...evidence, version: 1, evidenceRevision: 30 }),
      expect.objectContaining({ ...evidence, reason, state: 'ESCALATED', version: 2, evidenceRevision: 31 }),
    ]);
    await button(page, 'View latest evidence').click();
    await expect(expected).toHaveText('88');
    await button(page, 'View evidence for v2').click();
    await expect(expected).toHaveText('30');
  } finally {
    await other.close();
  }
});

test('a lost response after commit is reconciled by reading history without a second write', async ({ page }) => {
  await signIn(page, 'reviewer-alex');
  const data = JSON.parse(readFileSync(
    resolve(test.info().config.rootDir, '../../fixtures/ledgerops/provider_ahead.json'), 'utf8'));
  data.issues[0].object_id = 'uncertain-commit';
  const { headerName, token } = await read(page, '/csrf');
  const receipt = await page.request.post('/reports', { headers: { [headerName]: token }, data });
  expect(receipt.status()).toBe(201);
  const { id: reportId } = await receipt.json();
  await page.reload();
  await expect(page.getByTestId('case-state')).toHaveText('Open');
  const path = '/cases/' + (await read(page, '/cases')).cases[0].id;
  await submit(page, 'Claim case', path + '/claim', 200, { version: 0, reportId, ordinal: 0 });
  await expect(page.getByTestId('case-state')).toHaveText('Claimed');
  const note = 'One review even if the successful response is lost.';
  await reasonField(page).fill(note);
  await page.getByRole('radio', { name: 'Escalate' }).check();
  const writes: number[] = [];
  await page.route('**' + path + '/decisions', async route => {
    const response = await route.fetch();
    writes.push(response.status());
    await route.abort('failed');
  });
  await button(page, 'Record decision').click();
  await expect(page.getByRole('alert')).toContainText('Connection lost');
  await expect(button(page, 'Record decision')).toBeDisabled();
  await expect(reasonField(page)).toHaveValue(note);
  await button(page, 'Retry').click();
  await expect(page.getByTestId('case-state')).toHaveText('Escalated');
  await expect(page.getByTestId('history')).toContainText(note);
  await expect(reasonField(page)).toHaveCount(0);
  expect(writes).toEqual([200]);
  expect(await read(page, path + '/history')).toHaveLength(2);
});
