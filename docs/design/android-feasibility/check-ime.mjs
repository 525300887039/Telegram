// Final-state check after the manual keyboard sequence in expressive/API-IME.md.
// This does NOT automate a pinyin engine or prove keyboard visibility by itself.
import {execFileSync} from 'node:child_process';
import {mkdirSync,writeFileSync} from 'node:fs';
import assert from 'node:assert/strict';
const [adb,serial,expectedApi]=process.argv.slice(2);
if(!adb||!serial||!expectedApi)throw Error('Usage: node check-ime.mjs adb.exe serial expectedApi');
const run=(...a)=>execFileSync(adb,['-s',serial,...a],{encoding:'utf8',timeout:20000});
const sh=(...a)=>run('shell',...a);
const api=sh('getprop','ro.build.version.sdk').trim();assert.equal(api,expectedApi);
const raw=sh('run-as','local.tg.expressive','cat','shared_prefs/expressive.xml');
const draft=raw.match(/<string name="draft">([\s\S]*?)<\/string>/)?.[1].replace(/&#10;/g,'\n').replace(/\r+/g,'');
assert.equal(draft,'你好\n你','Expected committed Chinese + newline + deletion, preserved after restart');
const activity=sh('dumpsys','activity','activities');assert.ok(/(?:mResumedActivity|topResumedActivity|ResumedActivity)[^\n]*local.tg.expressive/.test(activity),'Study must be foreground');
const dir=new URL(`./expressive/evidence/api${api}-ime/`,import.meta.url);mkdirSync(dir,{recursive:true});
writeFileSync(new URL('restored-draft.png',dir),execFileSync(adb,['-s',serial,'exec-out','screencap','-p']));
writeFileSync(new URL('draft.xml',dir),raw);
const result=`PASS API ${api}: foreground Expressive study, exact final persisted draft "你好\\n你". Keyboard visibility, composition steps and back sequence are separately documented manual checks.`;
writeFileSync(new URL('result.txt',dir),result+'\n');console.log(result);
