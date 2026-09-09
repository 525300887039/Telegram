import {execFileSync} from 'node:child_process';
import {writeFileSync,mkdirSync} from 'node:fs';
import assert from 'node:assert/strict';
const [adb,serial]=process.argv.slice(2),pkg='local.tg.expressive';
if(!adb||!serial)throw Error('Usage: node check-expressive.mjs adb.exe serial');
const run=(...a)=>execFileSync(adb,['-s',serial,...a],{encoding:'utf8',timeout:20000});
const sh=(...a)=>run('shell',...a);
const wait=()=>new Promise(r=>setTimeout(r,1000));
const evidence=new URL('./expressive/evidence/',import.meta.url);mkdirSync(evidence,{recursive:true});
function xml(){sh('uiautomator','dump','/data/local/tmp/tg-expressive.xml');return sh('cat','/data/local/tmp/tg-expressive.xml');}
function tap(text){const s=xml().match(new RegExp('<node[^>]*text="'+text+'"[^>]*>'))?.[0];assert.ok(s,'Missing '+text);tapNode(s);}
function tapNode(s){const b=s.match(/bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/);assert.ok(b);sh('input','tap',String(Math.floor((+b[1]+ +b[3])/2)),String(Math.floor((+b[2]+ +b[4])/2)));}
function screenshot(name){writeFileSync(new URL(name,evidence),execFileSync(adb,['-s',serial,'exec-out','screencap','-p']));}
async function launch(){sh('am','start','-W','-n',pkg+'/.ExpressiveActivity');await wait();}
sh('pm','clear',pkg); // Clears only this disposable study.
await launch();assert.match(xml(),/林晓/);screenshot('list.png');
tap('未读');assert.doesNotMatch(xml(),/收藏消息/);tap('全部');assert.match(xml(),/林晓/);
tap('林晓');await wait();assert.match(xml(),/这个版本，我们一起试试？/);
tap('回复这条消息');assert.match(xml(),/回复林晓/);
let edit=xml().match(/<node[^>]*class="android.widget.EditText"[^>]*>/)?.[0];assert.ok(edit);tapNode(edit);sh('input','text','expressive_draft');await wait();
const ime=/mInputShown=true/.test(sh('dumpsys','input_method'));sh('input','keyevent','4');await wait();
if(ime)assert.match(xml(),/回复林晓/);else {console.log('SKIP IME assertion: soft keyboard not shown');if(!xml().includes('回复林晓'))tap('林晓');}
sh('input','keyevent','3');await wait();sh('am','force-stop',pkg);await launch();tap('林晓');await wait();assert.match(xml(),/expressive_draft/);assert.match(xml(),/回复林晓/);
screenshot('chat-draft.png');tap('发送');await wait();assert.match(xml(),/expressive_draft/);assert.doesNotMatch(xml(),/text="取消"/);
tap('深色');await wait();screenshot('chat-dark.png');tap('返回');await wait();assert.match(xml(),/搜索会话/);tap('林晓');await wait();assert.match(xml(),/expressive_draft/);
sh('input','keyevent','3');await wait();sh('am','force-stop',pkg);await launch();assert.match(xml(),/浅色/);tap('林晓');await wait();assert.doesNotMatch(xml(),/expressive_draft/);
const result='PASS API32 Compose launch; unread filter; chat/reply; draft and reply survive process restart; send clears reply and persisted draft; navigation retains in-memory message; theme persists. No API21/36 or production integration claim.';
writeFileSync(new URL('check.txt',evidence),result+'\n');console.log(result);
