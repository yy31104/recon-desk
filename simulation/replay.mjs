import { join } from 'node:path';
import { act, settled } from './browser-actions.mjs';

// Repeat the two independent reviewer plans with a fixed interleaving.
// Decisions use visible controls. The database is reserved for the scorer.
export async function replay({mobile,desk,viewer},output,interruptFixtures) {
  const x = {status:[],steps:[]};
  const reason = p => p.getByLabel('Decision reason');
  const expected = p => p.getByTestId('expected').innerText();
  const selected = p => p.getByRole('radio',{checked:true}).count();
  const photo = (p,name) => p.screenshot({path:join(output,name+'.png'),fullPage:true,animations:'disabled'});
  function name(p) { return p===mobile?'mobile':p===desk?'desk':'viewer'; }
  async function doStep(p,action,arg='') {
    const data = await act(p,action,arg);
    await settled(p);
    x.steps.push([name(p),action,arg]);
    return data;
  }
  async function claim(p) {
    const response = p.waitForResponse(r=>r.request().method()==='POST' && r.url().endsWith('/claim'));
    await doStep(p,'claim');
    x.status.push((await response).status());
  }
  const deskNote='For 12 Dec 2026, the ledger export shows 0 of 1 expected journal entries. Please verify the posting and export.';
  await Promise.all([
    doStep(desk,'note',deskNote),
    (async()=>{
      x.pending=await doStep(mobile,'pending');
      await doStep(mobile,'provenance');
      x.source=await doStep(mobile,'source');
    })()
  ]);
  await claim(mobile);
  await claim(desk); // The desktop queue still shows the item as open.
  x.conflict=await desk.getByRole('alert').isVisible();
  await doStep(desk,'refresh');
  x.retained=await reason(desk).inputValue()===deskNote && !await reason(desk).isEditable();
  x.ownerNote='Inventory: 1 expected journal entry, 0 in the export. Please verify the posting before closing.';
  await doStep(mobile,'note',x.ownerNote);
  x.preselected=await selected(mobile)>0;
  x.defaultAllowed=await mobile.getByRole('button',{name:'Record decision'}).isEnabled();
  await photo(mobile,'before-choice');
  await doStep(mobile,'escalate');
  await doStep(mobile,'save');
  await doStep(viewer,'refresh');
  x.handoff=(await viewer.getByTestId('history').innerText()).includes(x.ownerNote);
  x.writeControl=await viewer.getByRole('button',{name:/Claim case|Record decision/}).count()>0;
  x.stillPending=await doStep(viewer,'pending');
  await photo(viewer,'handoff');

  // Additional designed stress case. Sam is interrupted while comparing statement revisions.
  x.target=await interruptFixtures();
  await doStep(desk,'refresh');
  async function openCase(label) {
    const nav=desk.getByRole('navigation').getByRole('button');
    const choices=await nav.allInnerTexts();
    const next=choices.findIndex(t=>label.test(t.replace(/\s+/g,' ')));
    if(next<0) throw Error('Case not found: '+label);
    await doStep(desk,'case',String(next+1));
  }
  const openMissing = () => openCase(/Open.*Missing internal entry/i);
  await openMissing();
  const entries = desk.getByRole('combobox').locator('option');
  const options=await entries.allInnerTexts();
  const old=options.map((label,i)=>label.includes('Statement 1 ')?String(i+1):null).filter(Boolean);
  if(old.length!==2) throw Error('Expected two rows in statement 1');
  const choose = n => doStep(desk,'evidence',old[n]);
  await choose(1);
  if(await expected(desk)!=='5') throw Error('Unexpected original evidence');
  x.secondNote='Statement 1 shows five expected entries. Investigate the export before closing.';
  await doStep(desk,'note',x.secondNote);
  await doStep(desk,'escalate');
  await openCase(/Settlement timing difference/);
  await openMissing();
  x.onReturn=await expected(desk);
  x.sameDraft=await reason(desk).inputValue()===x.secondNote;
  await photo(desk,'after-interruption');
  await choose(0);
  x.otherEmpty=await reason(desk).inputValue()==='' && await selected(desk)===0;
  await choose(1);
  x.restored=await reason(desk).inputValue()===x.secondNote &&
    await desk.getByRole('radio',{name:'Escalate'}).isChecked();
  await doStep(desk,'claim');
  x.afterClaim=await expected(desk);
  // Re-select deliberately, even if the build reset the field, to test the server independently.
  await choose(1);
  await doStep(desk,'note',x.secondNote);
  await doStep(desk,'escalate');
  await doStep(desk,'save');
  await desk.reload();
  await settled(desk);
  await openCase(/Escalated.*Missing internal entry/i);
  // The newly imported discrepancy sorts ahead of the original. Verify the target identity.
  if(!(await desk.locator('main').innerText()).includes('40000000-0000-4000-8000-000000000004'))
    throw Error('Wrong case selected for final verification');
  x.onReload=await expected(desk);
  x.historyRow=await desk.getByTestId('history').getByText(/Evidence row 2/).count()===2;
  await photo(desk,'after-reload');
  return x;
}
