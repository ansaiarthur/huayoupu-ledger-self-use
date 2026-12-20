'use strict';
// Local browser fixture for the「指定应用」settings page (敲一敲识别). No Android data is used.
const assert=require('node:assert/strict'),path=require('node:path'),{pathToFileURL}=require('node:url');
const {chromium}=require(process.env.PLAYWRIGHT_MODULE||'playwright');
// 1x1 transparent PNG; the page must accept the native bridge's data: URLs under its CSP.
const ICON='data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==';
(async()=>{
 const browser=await chromium.launch({headless:true,...(process.env.CHROME_PATH?{executablePath:process.env.CHROME_PATH}:{})});
 try{
  for(const [width,height] of [[393,852],[320,740]]){
   const page=await browser.newPage({viewport:{width,height}}),errors=[];
   page.on('pageerror',e=>errors.push(e.message));
   await page.addInitScript((ICON)=>{
    const at=Date.now();window.calls={snapshot:0,tapApps:0,setTapPackages:[],icons:[]};
    window.fixtureApps=[
     {packageName:'com.dragon.read',label:'番茄小说',system:false},
     {packageName:'com.tencent.mm',label:'微信',system:false},
     {packageName:'com.eg.android.AlipayGphone',label:'支付宝',system:false},
     {packageName:'com.android.settings',label:'设置',system:true},
    ];
    window.fixtureSelected=['com.tencent.mm','com.eg.android.AlipayGphone'];
    const base=()=>({ok:true,channels:{ocr:{enabled:true,permitted:true}},accounts:[],bankOptions:[],recognitionTasks:[],records:[],automatic:{enabled:false,applications:[]},captureHealth:{ready:true,shakeReady:false,shakeStatus:'disabled',shakeMessage:'摇一摇已关闭'},automationRunning:false,
     tapRecognition:{enabled:true,permitted:true,status:'running',sensitivity:50,threshold:6,lastStrength:0,packages:[...fixtureSelected],packageLabels:{'com.tencent.mm':'微信','com.eg.android.AlipayGphone':'支付宝'}}});
    window.LedgerNative={
     snapshotFirst(){calls.snapshot++;return JSON.stringify({...base(),viewKey:JSON.stringify([fixtureSelected,Date.now()]),dataRevision:'1'})},
     recordPage(){return JSON.stringify({ok:true,reset:true})},recordDetails(){return JSON.stringify({ok:true,record:{},rawText:'',history:[]})},remember(){},
     tapApps(){calls.tapApps++;return JSON.stringify({ok:true,defaults:['com.tencent.mm','com.eg.android.AlipayGphone'],selected:[...fixtureSelected],apps:fixtureApps})},
     tapAppIcon(name){calls.icons.push(name);return ICON},
     setTapPackages(json){const list=JSON.parse(json);calls.setTapPackages.push(list);fixtureSelected=list;return JSON.stringify({ok:true,selected:list})},
    };
   },ICON);
   const webRoot=process.env.LEDGER_WEB_ROOT||path.resolve(__dirname,'../app/src/main/assets/web');
   await page.goto(pathToFileURL(path.join(webRoot,'index.html')).href);
   await page.evaluate(()=>{document.body.classList.add('native-app');go('settings')});
   await page.waitForTimeout(150);
   // Entry row: directly below 数据与隐私, same card, summary from the snapshot.
   const rows=await page.locator('.account-preferences>button').allTextContents();
   assert.equal(rows.length,4,JSON.stringify(rows));
   assert.match(rows[2],/数据与隐私/);assert.match(rows[3],/指定应用/);assert.match(rows[3],/微信、支付宝/);
   assert.equal(await page.locator('#tap-apps').isVisible(),true);
   const overflow=await page.evaluate(()=>({doc:document.documentElement.scrollWidth,win:innerWidth,card:document.querySelector('.account-preferences').getBoundingClientRect().height}));
   assert(overflow.doc<=overflow.win,`horizontal overflow ${JSON.stringify(overflow)}`);
   assert(overflow.card>=190&&overflow.card<=260,`card height ${overflow.card} should fit four rows`);
   await page.locator('#tap-apps').click();
   await page.waitForTimeout(350);
   assert.equal(await page.locator('#sheet-title').textContent(),'指定应用');
   assert.equal(await page.locator('.tap-app-chip').count(),2);
   assert.equal(await page.locator('.tap-app-chip[aria-pressed="true"]').count(),2);
   assert.match(await page.locator('#sheet-content').textContent(),/默认应用/);assert.match(await page.locator('#sheet-content').textContent(),/可添加应用/);
   assert.equal(await page.locator('#tap-apps-add').isVisible(),true);
   assert.equal(await page.locator('.tap-apps-warning').count(),0);
   // Icons arrive from the native bridge as data: URLs.
   await page.waitForTimeout(250);
   assert.equal(await page.locator('.tap-app-chip img').count(),2,'default app icons should render');
   assert.equal(await page.locator('.tap-app-chip img').first().evaluate(img=>img.complete&&img.naturalWidth>0),true,'icon data URL must decode');
   assert(callsIcons(await page.evaluate(()=>calls.icons)).includes('com.tencent.mm'));
   // Toggling a default app saves at once and updates the row summary behind the sheet.
   await page.locator('.tap-app-chip[data-tap-app="com.tencent.mm"]').click();
   await page.waitForTimeout(120);
   let saved=await page.evaluate(()=>calls.setTapPackages);
   assert.deepEqual(saved.at(-1),['com.eg.android.AlipayGphone']);
   assert.equal(await page.locator('.tap-app-chip[data-tap-app="com.tencent.mm"]').getAttribute('aria-pressed'),'false');
   assert.match(await page.locator('#tap-apps-summary').textContent(),/^支付宝$/);
   // Picker: search, select, back.
   await page.locator('#tap-apps-add').click();await page.waitForTimeout(350);
   assert.equal(await page.locator('#sheet-title').textContent(),'添加应用');
   assert.match(await page.locator('#tap-app-list').textContent(),/番茄小说/);assert.match(await page.locator('#tap-app-list').textContent(),/系统应用/);
   await page.locator('#tap-app-search').fill('番茄');await page.waitForTimeout(80);
   assert.equal(await page.locator('.tap-app-row').count(),1);
   await page.locator('.tap-app-row[data-tap-app="com.dragon.read"]').click();await page.waitForTimeout(80);
   assert.equal(await page.locator('.tap-app-row[data-tap-app="com.dragon.read"]').getAttribute('aria-pressed'),'true');
   saved=await page.evaluate(()=>calls.setTapPackages);
   assert.deepEqual(saved.at(-1),['com.eg.android.AlipayGphone','com.dragon.read']);
   await page.locator('#tap-apps-back').click();await page.waitForTimeout(350);
   assert.equal(await page.locator('#sheet-title').textContent(),'指定应用');
   assert.equal(await page.locator('.tap-app-chip[data-tap-app="com.dragon.read"]').count(),1);
   assert.match(await page.locator('#tap-apps-summary').textContent(),/支付宝、番茄小说/);
   assert.match(await page.locator('.tap-app-chip[data-tap-app="com.dragon.read"]').textContent(),/番茄小说/);
   // Remove the extra app through its chip, then everything: warning appears.
   await page.locator('.tap-app-chip[data-tap-app="com.dragon.read"]').click();await page.waitForTimeout(80);
   await page.locator('.tap-app-chip[data-tap-app="com.eg.android.AlipayGphone"]').click();await page.waitForTimeout(120);
   assert.equal(await page.locator('.tap-apps-warning').isVisible(),true);
   assert.match(await page.locator('.tap-apps-warning').textContent(),/未选择应用时，敲一敲不会响应/);
   assert.match(await page.locator('#tap-apps-summary').textContent(),/未选择/);
   saved=await page.evaluate(()=>calls.setTapPackages);
   assert.deepEqual(saved.at(-1),[]);
   assert.deepEqual(errors,[],'page errors: '+errors.join(' | '));
   console.log(`PASS ${width}x${height}: 指定应用 row, default chips with icons, picker search/select/back, instant saves, empty warning`);
   await page.close();
  }
 } finally {await browser.close()}
})().catch(e=>{console.error(e);process.exitCode=1});
function callsIcons(list){return Array.isArray(list)?list:[]}
