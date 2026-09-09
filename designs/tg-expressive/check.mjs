// Run: node check.mjs <Puppeteer-compatible module path or file URL> [CDP URL] [preview URL]
import assert from 'node:assert/strict';
const mod=await import(process.argv[2]||'puppeteer');
const puppeteer=mod.puppeteer||mod.default;
const browser=await puppeteer.connect({browserURL:process.argv[3]||'http://127.0.0.1:9233',defaultViewport:null});
const page=await browser.newPage();const errors=[];page.on('pageerror',e=>errors.push(e.message));
try {
 await page.setViewport({width:1440,height:1080,deviceScaleFactor:1});
 await page.goto(process.argv[4]||'http://127.0.0.1:4312/tg-expressive/',{waitUntil:'networkidle0'});
 assert.equal(await page.$$eval('.artboard',a=>a.length),6);
 for(const width of ['360','412']) {
  await page.select('#width',width);
  assert.equal(await page.$$eval('.phone',a=>a.filter(e=>e.scrollWidth>e.clientWidth).length),0);
  assert.equal(await page.$$eval('.phone button',a=>a.filter(e=>e.getBoundingClientRect().height<47).length),0);
  assert.equal(await page.$$eval('.phone button',a=>a.filter(e=>e.getBoundingClientRect().right>e.closest('.phone').getBoundingClientRect().right+1).length),0);
 }
 await page.click('#view-toggle');await page.click('#stage [data-action="chat"]');
 await page.click('#stage [data-action="reply"]');await page.type('#stage input[name="message"]','这个版本我今晚试一下');
 await page.click('#stage [data-action="back"]');await page.click('#stage [data-action="chat"]');
 assert.equal(await page.$eval('#stage input[name="message"]',e=>e.value),'这个版本我今晚试一下');
 assert.ok(await page.$('#stage .reply-strip'));
 await page.click('#stage .send');assert.ok(await page.$('#stage .failed'));
 const count=await page.$$eval('#stage .bubble',a=>a.length);
 await page.click('#stage [data-action="retry"]');assert.equal(await page.$('#stage .failed'),null);
 assert.equal(await page.$$eval('#stage .bubble',a=>a.length),count);
 assert.match(await page.$eval('#stage .conversation',e=>e.innerText),/已发送/);
 await page.click('#stage [data-action="back"]');await page.click('#stage [data-action="search"]');
 await page.click('#stage [data-action="clear-query"]');await page.type('#stage input[name="query"]','不存在的内容');
 assert.equal(await page.$$eval('#stage .result',a=>a.length),0);
 await page.click('#stage [data-action="clear-query"]');await page.type('#stage input[name="query"]','折叠屏');
 assert.equal(await page.$$eval('#stage .result',a=>a.length),3);
 await page.click('#stage [data-value="链接"]');assert.equal(await page.$$eval('#stage .result',a=>a.length),1);
 await page.click('#stage [data-action="result-channel"]');assert.ok(await page.$('#stage h1.highlight'));
 await page.click('#stage [data-action="back"]');assert.equal(await page.$eval('#stage input[name="query"]',e=>e.value),'折叠屏');
 assert.equal(await page.$$eval('#stage .result',a=>a.length),1);
 await page.click('#theme-toggle');assert.equal(await page.$eval('html',e=>e.dataset.theme),'dark');
 await page.select('#width','360');await page.setViewport({width:390,height:844,deviceScaleFactor:1});
 assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth),false);
 assert.equal(await page.$eval('#stage .phone',e=>e.scrollWidth>e.clientWidth),false);
 assert.deepEqual(errors,[]);
 console.log('PASS: six screens; 360/412 bounds and 48px targets; reply/draft preservation; failure/retry without duplication; search empty/filter/source/back; dark theme; mobile viewport; no JS errors.');
} finally {await page.close();await browser.disconnect();}
