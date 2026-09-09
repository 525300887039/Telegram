import {execFileSync} from 'node:child_process';
import {mkdirSync,writeFileSync} from 'node:fs';
import assert from 'node:assert/strict';
const [adb,serial,evidenceDir]=process.argv.slice(2);if(!adb||!serial)throw Error('Pass adb and serial, optionally an evidence directory');
const args=['-s',serial],sh=(...a)=>execFileSync(adb,[...args,'shell',...a],{encoding:'utf8',timeout:20000});
function xml(){sh('uiautomator','dump','/data/local/tmp/tg-readonly.xml');return sh('cat','/data/local/tmp/tg-readonly.xml');}
function tap(text){const n=xml().match(new RegExp('<node[^>]*text="'+text+'"[^>]*>'))?.[0];assert.ok(n);const b=n.match(/bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/).slice(1).map(Number);sh('input','tap',String((b[0]+b[2])/2),String((b[1]+b[3])/2));}
tap('真实会话');await new Promise(r=>setTimeout(r,1000));const real=xml();assert.match(real,/尚未登录账号/);assert.match(real,/Expressive · 本机会话列表/);assert.doesNotMatch(real,/text="林晓"|text="发送"|本地测试数据/);
const dir=evidenceDir ? new URL(evidenceDir.endsWith('/') ? evidenceDir : evidenceDir+'/') : new URL('./evidence/telegram-readonly/',import.meta.url);mkdirSync(dir,{recursive:true});writeFileSync(new URL('signed-out.png',dir),execFileSync(adb,[...args,'exec-out','screencap','-p']));
tap('演示');await new Promise(r=>setTimeout(r,600));assert.match(xml(),/text="林晓"/);
const result='PASS API'+sh('getprop','ro.build.version.sdk').trim()+': signed-out real-list empty state, read-only title and demo isolation. Authenticated dialogs NOT tested.';
writeFileSync(new URL('signed-out-result.txt',dir),result+'\n');console.log(result);
