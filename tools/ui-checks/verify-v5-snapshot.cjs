// Live verification of v5 on the debug build's WebView (CDP on 127.0.0.1:9333).
// Read-only except where explicitly stated; prints JSON so it can be quoted in the report.
const { chromium } = require(process.env.PLAYWRIGHT_MODULE);
const CDP = process.env.CDP_URL || 'http://127.0.0.1:9333';
(async () => {
  const browser = await chromium.connectOverCDP(CDP);
  const pages = browser.contexts().flatMap(c => c.pages());
  if (!pages.length) throw new Error('no WebView page found');
  const page = pages[0];
  const out = await page.evaluate(() => {
    const snap = JSON.parse(native.snapshot());
    return {
      version: snap.version,
      tapRecognition: snap.tapRecognition,
      tapEventsTail: (() => { try { const e = JSON.parse(native.diagnosticExport ? native.diagnosticExport() : '{}'); return e; } catch (_) { return null; } })(),
    };
  });
  console.log(JSON.stringify(out, null, 2));
  await browser.close();
})().catch(e => { console.error('FAIL', e.message); process.exit(1); });
