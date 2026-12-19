const { chromium } = require(process.env.PLAYWRIGHT_MODULE);
(async () => {
  const b = await chromium.connectOverCDP('http://127.0.0.1:9333');
  const p = b.contexts().flatMap(c=>c.pages())[0];
  const s = await p.evaluate(() => {
    const rows=[];
    for(const t of (recognitionTasks||[])){
      const d=t.diagnostic||{};
      if(d.timing) rows.push({id:t.id,status:t.status,origin:t.origin,timing:d.timing});
    }
    return rows;
  });
  console.log(JSON.stringify(s,null,2));
  await b.close();
})().catch(e=>{console.error('ERR',e.message);process.exit(1)});
