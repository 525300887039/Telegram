// Usage: node check-device.mjs <adb.exe> <serial>. Requires the debug APK installed.
import {execFileSync} from 'node:child_process';
import assert from 'node:assert/strict';
const [adb,serial]=process.argv.slice(2);
if(!adb||!serial)throw new Error('Pass adb executable and device serial');
const run=(...args)=>execFileSync(adb,['-s',serial,...args],{encoding:'utf8',timeout:15000});
const shell=(...args)=>run('shell',...args);
const pkg='local.tg.feasibility';
const wait=()=>new Promise(r=>setTimeout(r,800));
async function launch(){shell('am','start','-W','-n',pkg+'/.ChatProbeActivity');await wait();}
function nodes(){shell('uiautomator','dump','/data/local/tmp/tg-probe.xml');return shell('cat','/data/local/tmp/tg-probe.xml');}
function tap(xml,pattern){const node=xml.match(pattern)?.[0];assert.ok(node,'UI node missing');const b=node.match(/bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/);assert.ok(b);shell('input','tap',String((+b[1]+ +b[3])/2),String((+b[2]+ +b[4])/2));}
shell('pm','clear',pkg); // Only reset this disposable probe's data for a repeatable check.
await launch();
let xml=nodes();assert.match(xml,/消息 9999/);assert.match(xml,/text="发送"[^>]*enabled="false"/);
tap(xml,/<node[^>]*class="android.widget.EditText"[^>]*>/);
shell('input','text','draft_probe_507');await wait();
const imeShown=/mInputShown=true/.test(shell('dumpsys','input_method'));
shell('input','keyevent','4');await wait();
if(imeShown)assert.ok(/(?:mResumedActivity|topResumedActivity|ResumedActivity)[^\n]*local.tg.feasibility/.test(shell('dumpsys','activity','activities')),'Back should dismiss visible IME before leaving Activity');
else console.log('SKIP IME-back assertion: emulator did not report a visible soft keyboard');
shell('input','keyevent','3');await wait();shell('am','force-stop',pkg);await launch();
xml=nodes();assert.match(xml,/text="draft_probe_507"/);
tap(xml,/<node[^>]*text="发送"[^>]*>/);await wait();
xml=nodes();assert.equal((xml.match(/text="draft_probe_507"/g)||[]).length,1);assert.match(xml,/text="发送"[^>]*enabled="false"/);
shell('input','keyevent','3');await wait();shell('am','force-stop',pkg);await launch();
assert.doesNotMatch(nodes(),/text="draft_probe_507"/);
console.log('PASS: 10000-row bottom visible; empty send disabled; draft survived background + process restart; send added once and cleared persisted draft. Does not prove IME visibility, frame performance, API21/36 or Telegram integration.');
