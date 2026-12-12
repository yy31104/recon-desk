import { createInterface } from 'node:readline';
import { writeFile } from 'node:fs/promises';
import { join } from 'node:path';

const help = 'mobile|desk|viewer + see, claim, note TEXT, clear, resolve, escalate, save, refresh, pending, source, provenance, case N, evidence N, history N. Number from 1. Type end to stop. Use synthetic text only.';

async function report(page, link) {
  if (!await link.isVisible()) throw Error();
  const href = await link.getAttribute('href');
  if (!/^\/reports\/[\da-f-]{36}$/.test(href)) throw Error();
  const [tab] = await Promise.all([
    page.context().waitForEvent('page', { timeout: 5000 }),
    link.click({ timeout: 3000 }),
  ]);
  try {
    await tab.waitForURL(new URL(href, page.url()).href, { timeout: 5000 });
    const raw = await tab.locator('pre').first().innerText({ timeout: 3000 });
    const { business_date, statement_version, issues, unsettled_provider_keys,
      settlement_complete, reconciled } = JSON.parse(raw);
    if (!Array.isArray(issues)) throw Error();
    return { business_date, statement_version, issues, unsettled_provider_keys, settlement_complete, reconciled };
  } finally { await tab.close(); }
}

export async function act(page, action, arg) {
  const button = name => page.getByRole('button', { name, exact: true });
  const options = { timeout: 3000 };
  const number = /^[1-9]\d{0,2}$/.test(arg) ? Number(arg) - 1 : undefined;
  if (['case','evidence','history'].includes(action) && number === undefined) throw Error();
  if (action === 'see') return;
  if (action === 'source') return report(page, page.getByRole('link', { name: /Source JSON/ }));
  if (action === 'pending') return report(page, page.locator('.pending a').first());
  if (action === 'history') return report(page, page.locator('.history a').nth(number));
  if (action === 'provenance') return page.locator('summary').click(options);
  if (action === 'evidence') return void await page.getByRole('combobox').selectOption({ index: number }, options);
  if (action === 'case') return page.getByRole('navigation').getByRole('button').nth(number).click(options);
  if (action === 'note' || action === 'clear') {
    if (action === 'note' && (!arg || arg.length > 1000 || /[\x00-\x1f]|:\/\//.test(arg))) throw Error();
    return page.getByLabel('Decision reason').fill(action === 'clear' ? '' : arg, options);
  }
  if (action === 'resolve' || action === 'escalate')
    return page.getByRole('radio', { name: action === 'resolve' ? 'Resolve' : 'Escalate' }).check(options);
  if (action === 'refresh') return button(await button('Refresh case').isVisible() ? 'Refresh case' : 'Refresh queue').click(options);
  const name = action === 'claim' ? 'Claim case' : action === 'save' ? 'Record decision' : null;
  if (!name || !await button(name).isVisible() || !await button(name).isEnabled()) throw Error();
  await button(name).click(options);
}

export async function settled(page) {
  await page.evaluate(() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(() => done()))));
  await page.locator('.shell[aria-busy="false"]').waitFor({ state: 'visible', timeout: 18000 });
}

async function observe(page, output, name) {
  await settled(page);
  const controls = await page.locator('button, a, textarea, input[type=radio], select, summary').evaluateAll(els =>
    els.filter(e => e.getClientRects().length).map(e => ({
      name: e.getAttribute('aria-label') || e.labels?.[0]?.innerText || e.innerText.trim(),
      disabled: e.matches(':disabled') || !!e.readOnly,
      checked: e.type === 'radio' ? e.checked : undefined,
      note: e.tagName === 'TEXTAREA' ? e.value : undefined,
      options: e.options && [...e.options].map(o => ({ text: o.text, selected: o.selected })),
    })));
  const text = await page.locator('body').innerText();
  await page.screenshot({ path: join(output, name), fullPage: true, animations: 'disabled' });
  return { text, controls, screenshot: name };
}

export async function live(pages, output) {
  const input = createInterface({ input: process.stdin, crlfDelay: Infinity, terminal: false });
  const trace = { synthetic: true, steps: [] };
  const timer = setTimeout(() => input.close(), 300000);
  try {
    console.log(help);
    for await (const line of input) {
      timer.refresh();
      if (line.trim() === 'end') break;
      const [, actor, action, arg = ''] = line.trim().match(/^(mobile|desk|viewer) +([a-z]+)(?: +(.+))?$/) || [];
      if (!actor) { console.log(help); continue; }
      const page = pages[actor], step = { actor, action };
      try { step.report = await act(page, action, arg); }
      catch { step.error = 'Action unavailable. Check current controls.'; }
      const id = trace.steps.length + 1;
      try { step.view = await observe(page, output, 'step-' + id + '-' + actor + '.png'); }
      catch { step.error = 'Signed-in workspace unavailable.'; }
      trace.steps.push(step);
      await writeFile(join(output, 'live.json'), JSON.stringify(trace, null, 2) + '\n');
      console.log(JSON.stringify(step));
      if (id >= 50 || !step.view) break;
    }
  } finally {
    clearTimeout(timer);
    input.close();
    process.stdin.pause();
  }
  return trace;
}
