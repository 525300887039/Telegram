import {execFileSync} from 'node:child_process';
import {closeSync, mkdirSync, openSync, readFileSync, writeFileSync} from 'node:fs';
import assert from 'node:assert/strict';

const [adb, serial, evidenceDir] = process.argv.slice(2);
if (!adb || !serial) throw Error('Usage: node check-expressive-layout.mjs adb serial [evidence-directory-url] (signed-out task device with test APK installed)');
const pkg = 'org.telegram.messenger.beta';
const run = (...args) => execFileSync(adb, ['-s', serial, ...args], {encoding: 'utf8', timeout: 90000});
const sh = (...args) => run('shell', ...args);
const dir = evidenceDir ? new URL(evidenceDir.endsWith('/') ? evidenceDir : evidenceDir + '/') : new URL('./evidence/telegram-layout/', import.meta.url);
mkdirSync(dir, {recursive: true});
const originalFont = sh('settings', 'get', 'system', 'font_scale').trim();
const environment = {
    serial, api: sh('getprop', 'ro.build.version.sdk').trim(),
    size: sh('wm', 'size').trim(), density: sh('wm', 'density').trim(),
    originalFont, testFont: 2,
    wifi: sh('settings', 'get', 'global', 'wifi_on').trim(),
    data: sh('settings', 'get', 'global', 'mobile_data').trim(),
    direction: 'Offline instrumentation temporarily sets LocaleController.isRTL; no language pack is changed.'
};
writeFileSync(new URL('environment.json', dir), JSON.stringify(environment, null, 2) + '\n');
async function applyFont(value) {
    sh('settings', value === 'null' ? 'delete' : 'put', 'system', 'font_scale', ...(value === 'null' ? [] : [value]));
    // API21 reads this setting into Resources at boot, unlike newer Android versions.
    if (Number(environment.api) === 21) {
        run('reboot');
        await new Promise(resolve => setTimeout(resolve, 3000));
        const deadline = Date.now() + 60000;
        while (Date.now() < deadline) {
            try { if (sh('getprop', 'sys.boot_completed').trim() === '1') { sh('input', 'keyevent', 'KEYCODE_WAKEUP'); return; } } catch {}
            await new Promise(resolve => setTimeout(resolve, 1000));
        }
        throw Error('API21 did not finish rebooting after font change');
    }
}
try {
    // Remote language callbacks can reset the synthetic RTL flag; fixtures run offline.
    sh('svc', 'wifi', 'disable');
    sh('svc', 'data', 'disable');
    await applyFont('2.0');
    for (const direction of ['ltr', 'rtl']) {
        const log = new URL(direction + '-result.txt', dir);
        const fd = openSync(log, 'w');
        try {
            execFileSync(adb, ['-s', serial, 'shell', 'am', 'instrument', '-w', '-e', 'layout', direction, pkg + '.test/org.telegram.debug.ReadOnlyDialogsCheck'], {stdio: ['ignore', fd, fd], timeout: 90000});
        } finally { closeSync(fd); }
        const result = readFileSync(log, 'utf8');
        assert.match(result, new RegExp('PASS 200% ' + direction + ' layout:'));
        assert.doesNotMatch(result, /FAIL/);
        for (const screen of ['list', 'keyboard', 'readonly']) {
            const name = `layout-${direction}-${screen}.png`;
            writeFileSync(new URL(name, dir), execFileSync(adb, ['-s', serial, 'exec-out', 'run-as', pkg, 'cat', 'files/' + name], {timeout: 10000}));
        }
        console.log(`PASS API${environment.api}: 200% ${direction} geometry and keyboard check; screenshots saved for review.`);
    }
} finally {
    try {
        await applyFont(originalFont);
        sh('am', 'force-stop', pkg);
        sh('am', 'start', '-W', '-n', pkg + '/org.telegram.ui.expressive.ExpressiveActivity', '-a', 'org.telegram.messenger.DEBUG_EXPRESSIVE');
        assert.equal(sh('settings', 'get', 'system', 'font_scale').trim(), originalFont, 'Original font setting was not restored');
    } finally {
        sh('svc', 'wifi', environment.wifi === '1' ? 'enable' : 'disable');
        sh('svc', 'data', environment.data === '1' ? 'enable' : 'disable');
    }
    console.log('Original font and network settings restored; normal debug page reopened.');
}
