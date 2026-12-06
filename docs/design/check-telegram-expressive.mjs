import {execFileSync} from 'node:child_process';
import {mkdirSync,writeFileSync} from 'node:fs';
import assert from 'node:assert/strict';
const [adb,serial,evidenceDir]=process.argv.slice(2);if(!adb||!serial)throw Error('Usage: node check-telegram-expressive.mjs adb serial [evidence-directory-url]');
const pkg='org.telegram.messenger.beta',run=(...a)=>execFileSync(adb,['-s',serial,...a],{encoding:'utf8',timeout:25000}),sh=(...a)=>run('shell',...a);
const wait=()=>new Promise(r=>setTimeout(r,1200));const dir=evidenceDir ? new URL(evidenceDir.endsWith('/') ? evidenceDir : evidenceDir+'/') : new URL('./evidence/telegram-expressive/',import.meta.url);mkdirSync(dir,{recursive:true});
function xml(){sh('uiautomator','dump','/data/local/tmp/tg-integration.xml');return sh('cat','/data/local/tmp/tg-integration.xml');}
function tapText(text){let n=xml().match(new RegExp('<node[^>]*text="'+text+'"[^>]*>'))?.[0];assert.ok(n,'Missing '+text);tap(n);}
function tap(n){let b=n.match(/bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/).slice(1).map(Number);sh('input','tap',String((b[0]+b[2])/2),String((b[1]+b[3])/2));}
function shot(n){writeFileSync(new URL(n+'.png',dir),execFileSync(adb,['-s',serial,'exec-out','screencap','-p']));}
// Run on the task-only device. Do not clear Telegram data or bypass the passcode screen.
sh('am','start','-W','-n',pkg+'/org.telegram.ui.expressive.ExpressiveActivity','-a','org.telegram.messenger.DEBUG_EXPRESSIVE');await wait();assert.match(xml(),/本地测试数据/);
sh('am','start','-W','-n',pkg+'/org.telegram.ui.expressive.ExpressiveActivity','-a','org.telegram.messenger.DEBUG_EXPRESSIVE');await wait();shot('list');
tapText('林晓');await wait();tapText('回复这条消息');await wait();const e=xml().match(/<node[^>]*class="android.widget.EditText"[^>]*>/)?.[0];assert.ok(e);tap(e);await wait();sh('input','text','integration_probe');await wait();shot('keyboard');
sh('input','keyevent','4');await wait();assert.match(xml(),/回复林晓/);shot('draft');
if(xml().includes('text="深色"'))tapText('深色');await wait();shot('dark');tapText('返回');await wait();assert.match(xml(),/本地测试数据/);tapText('关闭');await wait();assert.doesNotMatch(xml(),/本地测试数据/);shot('closed');
sh('am','start','-W','-n',pkg+'/org.telegram.ui.expressive.ExpressiveActivity','-a','org.telegram.messenger.DEBUG_EXPRESSIVE');await wait();tapText('林晓');await wait();assert.match(xml(),/integration_probe/);assert.match(xml(),/回复林晓/);tapText('发送');await wait();assert.doesNotMatch(xml(),/text="取消"/);assert.match(xml(),/integration_probe/);shot('sent');
const result='PASS API'+sh('getprop','ro.build.version.sdk').trim()+': Telegram BaseFragment debug page, local reply/draft, keyboard-back retains chat, close exits study, reopen restores draft/reply, local send clears reply. No login or real send. Theme and keyboard screenshots require visual review.';writeFileSync(new URL('result.txt',dir),result+'\n');console.log(result);
