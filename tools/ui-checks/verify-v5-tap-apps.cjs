// Live check of the「指定应用」page on the phone (debug build, CDP on 127.0.0.1:9333).
// Opens the real settings page and sheet, reads the real app list/icons, toggles one app and
// restores the original selection. Screenshots go to SHOT_DIR when set.
const path = require('path');
const fs = require('fs');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE);
const CDP = process.env.CDP_URL || 'http://127.0.0.1:9333';
(async () => {
  const browser = await chromium.connectOverCDP(CDP);
  const pages = browser.contexts().flatMap(c => c.pages());
  if (!pages.length) throw new Error('no WebView page found');
  const page = pages[0];
  const shotDir = process.env.SHOT_DIR;
  const shot = async (name) => { if (shotDir) await page.screenshot({ path: path.join(shotDir, name) }); };

  await page.evaluate(() => { go('settings'); const s = document.querySelector('#settings'); s.scrollTop = s.scrollHeight; });
  await page.waitForTimeout(500);
  await shot('device-settings-bottom.png');
  const summaryBefore = await page.locator('#tap-apps-summary').textContent();
  console.log('row summary:', summaryBefore);

  await page.locator('#tap-apps').click();
  await page.waitForTimeout(900);
  await shot('device-tap-apps-sheet.png');
  const sheet = await page.evaluate(() => ({
    title: document.getElementById('sheet-title').textContent,
    chips: Array.from(document.querySelectorAll('.tap-app-chip')).map(b => ({
      pkg: b.dataset.tapApp, label: b.querySelector('.tap-app-name').textContent.trim(), pressed: b.getAttribute('aria-pressed'),
      img: !!b.querySelector('img'), srcPrefix: (b.querySelector('img')?.src || '').slice(0, 30),
    })),
    warning: !!document.querySelector('.tap-apps-warning'),
  }));
  console.log('sheet:', JSON.stringify(sheet));
  const iconOk = await page.evaluate(() => Array.from(document.querySelectorAll('.tap-app-chip img')).map(i => ({ w: i.naturalWidth, h: i.naturalHeight })));
  console.log('icon sizes:', JSON.stringify(iconOk));

  await page.locator('#tap-apps-add').click();
  await page.waitForTimeout(900);
  await shot('device-tap-apps-picker.png');
  const picker = await page.evaluate(() => ({
    title: document.getElementById('sheet-title').textContent,
    total: document.querySelectorAll('.tap-app-row').length,
    first: Array.from(document.querySelectorAll('.tap-app-row')).slice(0, 6).map(r => r.querySelector('b').textContent + ' | ' + r.querySelector('small').textContent),
    caption: !!document.querySelector('.tap-app-caption'),
  }));
  console.log('picker:', JSON.stringify(picker));
  const iconsLoaded = await page.evaluate(() => Array.from(document.querySelectorAll('.tap-app-row img')).filter(i => i.naturalWidth > 0).length);
  console.log('picker icons decoded:', iconsLoaded);

  // Toggle one non-default app on, check it is saved and visible, then toggle it back off.
  const target = await page.evaluate(() => {
    const row = Array.from(document.querySelectorAll('.tap-app-row')).find(r => r.getAttribute('aria-pressed') === 'false' && r.dataset.tapApp !== 'com.tencent.mm' && r.dataset.tapApp !== 'com.eg.android.AlipayGphone');
    return row ? { pkg: row.dataset.tapApp, label: row.querySelector('b').textContent } : null;
  });
  console.log('extra candidate:', JSON.stringify(target));
  if (target) {
    await page.locator(`.tap-app-row[data-tap-app="${target.pkg}"]`).click();
    await page.waitForTimeout(400);
    const afterOn = await page.evaluate(() => JSON.parse(native.snapshot()).tapRecognition.packages);
    console.log('after selecting extra:', JSON.stringify(afterOn));
    await page.locator(`.tap-app-row[data-tap-app="${target.pkg}"]`).click();
    await page.waitForTimeout(400);
    const afterOff = await page.evaluate(() => JSON.parse(native.snapshot()).tapRecognition.packages);
    console.log('after removing extra:', JSON.stringify(afterOff));
  }
  await page.locator('#tap-apps-back').click();
  await page.waitForTimeout(700);
  await shot('device-tap-apps-sheet-after-back.png');
  await page.evaluate(() => closeSheet());
  await page.waitForTimeout(300);
  const finalSnap = await page.evaluate(() => JSON.parse(native.snapshot()).tapRecognition);
  console.log('final packages:', JSON.stringify(finalSnap.packages), 'threshold:', finalSnap.threshold, 'sensitivity:', finalSnap.sensitivity);
  await browser.close();
})().catch(e => { console.error('FAIL', e); process.exit(1); });
