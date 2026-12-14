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
