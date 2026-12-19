// Live verification of the third-round changes against the debug build's WebView.
// Reads the real ledger state through CDP; never mutates data unless asked to.
const path = require('path');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE);

const CDP = process.env.CDP_URL || 'http://127.0.0.1:9333';

(async () => {
  const browser = await chromium.connectOverCDP(CDP);
  const contexts = browser.contexts();
  const pages = contexts.flatMap(c => c.pages());
  if (!pages.length) throw new Error('no WebView page found');
  const page = pages[0];

  const state = await page.evaluate(() => ({
    month,
    filter,
    recordsCount: (records || []).length,
    tasksCount: (recognitionTasks || []).length,
    // What the income tab currently shows in the timeline.
    incomeTimeline: (() => {
      const before = filter;
      filter = 'income';
      const search = String(query || '').toLowerCase();
      const shown = records.filter(r => (r.state === 'POSTED' || r.state === 'REVIEW')
        && (query || localMonth(r.occurredAt) === month)
        && (filter === 'income' ? r.direction === 'INCOME' : r.direction !== 'INCOME'));
      const attempts = filter === 'income' ? [] : recognitionTasks.filter(t => !t.recordId);
      filter = before;
      return { records: shown.length, attempts: attempts.length };
    })(),
    // Every day-clear button rendered in the current month/filter.
    dayClearButtons: Array.from(document.querySelectorAll('[data-day-clear]')).map(b => ({
      day: b.dataset.dayClear, text: b.textContent.trim(), aria: b.getAttribute('aria-label'),
    })),
    // The rows the cleanup would target, computed exactly like the page does.
    clearable: (() => {
      const items = (recognitionTasks || []).map(t => ({ task: t }))
        .concat((records || []).map(r => ({ record: r })));
      const tasks = items.filter(i => i.task && String(i.task.origin || '').startsWith('tap:')
        && ['NO_BILL', 'FAILED'].includes(i.task.status));
      const recs = items.filter(i => i.record && i.record.state === 'REVIEW'
        && i.record.amountCents === null && String(i.record.origin || '').startsWith('tap:'));
      return {
        tasks: tasks.map(i => ({ id: i.task.id, status: i.task.status, origin: i.task.origin })),
        records: recs.map(i => ({ id: i.record.id, amountCents: i.record.amountCents, origin: i.record.origin })),
      };
    })(),
    // Rows that must never be cleared, for the assertion below.
    protectedRows: (() => {
      const items = (recognitionTasks || []).map(t => ({ task: t }))
        .concat((records || []).map(r => ({ record: r })));
      return items.filter(i => {
        if (i.task) {
          const t = i.task;
          if (t.recordId) return true;
          if (!String(t.origin || '').startsWith('tap:')) return true;
          return !['NO_BILL', 'FAILED'].includes(t.status);
        }
        const r = i.record;
        if (r.state === 'POSTED') return true;
        if (r.state === 'REVIEW' && r.amountCents !== null) return true;
        return !String(r.origin || '').startsWith('tap:');
      }).length;
    })(),
    hasClearBridge: typeof (window.LedgerNative && window.LedgerNative.clearUnrecognized) === 'function',
  }));

  console.log(JSON.stringify(state, null, 2));
  await browser.close();
})().catch(e => { console.error('FAIL', e.message); process.exit(1); });
