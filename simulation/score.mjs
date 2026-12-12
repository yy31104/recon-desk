// Fixed, model-independent oracles. These checks do not assign UX satisfaction scores.
export function score(r, audit, original) {
  const checks = [];
  function test(check,pass) { checks.push({check,pass:Boolean(pass)}); }
  const main = audit.filter(e=>e.object_id.endsWith('0003'));
  const interrupted = audit.filter(e=>e.object_id.endsWith('0004'));
  const pair = (events,user) => events.length===2 &&
    events[0].version===1 && events[0].state==='CLAIMED' &&
    events[1].version===2 && events[1].state==='ESCALATED' &&
    events.every(e=>e.owner===user && e.actor===user);
  test('Evidence opened from both reports', r.source.issues[0]?.expected===1 &&
    r.source.issues[0]?.actual===0 && r.pending.issues.length===0 &&
    r.pending.settlement_complete===false && r.pending.unsettled_provider_keys.length===1);
  test('Stale claimant gets 409 and keeps draft', r.status.join(',')==='200,409' && r.conflict && r.retained);
  test('No implicit closure after entering a reason', !r.preselected && !r.defaultAllowed);
  test('One owner, two committed events', pair(main, 'reviewer-alex') &&
    main.every(e=>e.digest===original && e.ordinal===0) && main[1].reason===r.ownerNote);
  test('Read-only handover still shows pending item', r.handoff && !r.writeControl && !r.stillPending.reconciled);
  test('Interrupted reviewer returns to chosen row', r.onReturn==='5' && r.sameDraft);
  test('Switching evidence isolates draft and choice', r.otherEmpty && r.restored);
  test('Claim keeps chosen observation visible', r.afterClaim==='5');
  test('Audit retains selected row for both actions', pair(interrupted, 'reviewer-sam') &&
    interrupted.every(e=>e.ordinal===1 && e.expected===5 && e.statement_version===1 && e.digest===r.target)
    && interrupted[1].reason===r.secondNote && audit.length===4);
  test('History identifies the saved row on reload', r.historyRow && r.onReload==='5');
  return checks;
}
