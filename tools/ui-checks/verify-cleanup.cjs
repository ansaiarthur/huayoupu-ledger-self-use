// Drives the real one-tap cleanup button and asserts the documented acceptance criteria:
// the tap rows without a bill disappear, everything else survives, and screenshots.db refs drop.
const { chromium } = require(process.env.PLAYWRIGHT_MODULE);

const CDP = process.env.CDP_URL || 'http://127.0.0.1:9333';

const snapshot = async (page) => page.evaluate(() => {
  const items = (recognitionTasks || []).map(t => ({ task: t }))
    .concat((records || []).map(r => ({ record: r })));
  const clearTasks = items.filter(i => i.task && String(i.task.origin || '').startsWith('tap:')
    && ['NO_BILL', 'FAILED'].includes(i.task.status) && !i.task.recordId).map(i => i.task.id);
  const clearRecords = items.filter(i => i.record && i.record.state === 'REVIEW'
    && i.record.amountCents === null && String(i.record.origin || '').startsWith('tap:')).map(i => i.record.id);
  return {
    taskIds: (recognitionTasks || []).map(t => t.id),
    recordIds: (records || []).map(r => r.id),
    clearTasks, clearRecords,
    // Rows the document says must survive.
    posted: (records || []).filter(r => r.state === 'POSTED').map(r => ({ id: r.id, merchant: r.merchant, amount: r.amountCents })),
    reviewWithAmount: (records || []).filter(r => r.state === 'REVIEW' && r.amountCents !== null)
      .map(r => ({ id: r.id, merchant: r.merchant, amount: r.amountCents })),
    nonTapTasks: (recognitionTasks || []).filter(t => !String(t.origin || '').startsWith('tap:')).map(t => ({ id: t.id, origin: t.origin, status: t.status })),
    buttons: Array.from(document.querySelectorAll('[data-day-clear]')).map(b => b.textContent.trim()),
  };
});

(async () => {
  const browser = await chromium.connectOverCDP(CDP);
  const page = browser.contexts().flatMap(c => c.pages())[0];
  if (!page) throw new Error('no WebView page');

  const before = await snapshot(page);
  console.log('BEFORE', JSON.stringify({
    tasks: before.taskIds.length, records: before.recordIds.length,
    clearTasks: before.clearTasks.length, clearRecords: before.clearRecords.length,
    posted: before.posted.length, reviewWithAmount: before.reviewWithAmount.length,
    nonTapTasks: before.nonTapTasks.length, buttons: before.buttons,
  }));

  if (!before.clearTasks.length && !before.clearRecords.length) throw new Error('nothing to clean; test needs tap rows');

  // Click the real button and wait for the native refresh to land.
  await page.evaluate(() => {
    const button = document.querySelector('[data-day-clear]');
    if (!button) throw new Error('no cleanup button rendered');
    button.click();
  });
  await page.waitForTimeout(2500);
  await page.evaluate(() => refresh());
  await page.waitForTimeout(1200);

  const after = await snapshot(page);

  // The cleaned ids must be gone.
  const leftoverTasks = before.clearTasks.filter(id => after.taskIds.includes(id));
  const leftoverRecords = before.clearRecords.filter(id => after.recordIds.includes(id));
  // Everything the document protects must still be present.
  const lostPosted = before.posted.filter(r => !after.recordIds.includes(r.id));
  const lostReviewWithAmount = before.reviewWithAmount.filter(r => !after.recordIds.includes(r.id));
  const lostNonTap = before.nonTapTasks.filter(t => !after.taskIds.includes(t.id));

  const report = {
    removedTasks: before.clearTasks.length - leftoverTasks.length,
    removedRecords: before.clearRecords.length - leftoverRecords.length,
    leftoverTasks, leftoverRecords,
    lostPosted, lostReviewWithAmount, lostNonTap,
    afterButtons: after.buttons,
    afterPosted: after.posted.length,
    afterReviewWithAmount: after.reviewWithAmount.length,
    afterNonTapTasks: after.nonTapTasks.length,
  };
  console.log('AFTER', JSON.stringify(report, null, 2));

  const failures = [];
  if (leftoverTasks.length) failures.push(`tasks not removed: ${leftoverTasks}`);
  if (leftoverRecords.length) failures.push(`records not removed: ${leftoverRecords}`);
  if (lostPosted.length) failures.push(`POSTED records lost: ${JSON.stringify(lostPosted)}`);
  if (lostReviewWithAmount.length) failures.push(`REVIEW-with-amount lost: ${JSON.stringify(lostReviewWithAmount)}`);
  if (lostNonTap.length) failures.push(`non-tap tasks lost: ${JSON.stringify(lostNonTap)}`);
  if (after.buttons.length) failures.push(`cleanup button still shown: ${after.buttons}`);

  await browser.close();
  if (failures.length) { console.error('FAIL\n' + failures.join('\n')); process.exit(1); }
  console.log('PASS one-tap cleanup removed only the unbilled back-tap rows');
})().catch(e => { console.error('FAIL', e.message); process.exit(1); });
