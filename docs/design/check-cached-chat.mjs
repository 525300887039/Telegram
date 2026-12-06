import {execFileSync} from 'node:child_process';
import {closeSync, mkdirSync, openSync, readFileSync, writeFileSync} from 'node:fs';
import assert from 'node:assert/strict';
const [adb, serial, evidenceDir, phaseArg] = process.argv.slice(2);
const phases = phaseArg ? phaseArg.split(',') : ['fixture', 'restore', 'history', 'business', 'transfers', 'transfer-restore'];
assert.ok(phases.every(phase => ['fixture', 'restore', 'history', 'business', 'transfers', 'transfer-restore', 'navigation', 'permissions', 'route-a', 'daily', 'screens', 'adaptive'].includes(phase)));
if (!adb || !serial || !evidenceDir) throw Error('Usage: node check-cached-chat.mjs adb serial evidence-directory-url (signed-out task device)');
const pkg = 'org.telegram.messenger.beta';
const run = (...args) => execFileSync(adb, ['-s', serial, ...args], {encoding: 'utf8', timeout: 20000});
const sh = (...args) => run('shell', ...args);
const dir = new URL(evidenceDir.endsWith('/') ? evidenceDir : evidenceDir + '/');
mkdirSync(dir, {recursive: true});
const environment = {serial, api: sh('getprop', 'ro.build.version.sdk').trim(), size: sh('wm', 'size').trim(),
    density: sh('wm', 'density').trim(), fontScale: sh('settings', 'get', 'system', 'font_scale').trim(),
    wifi: sh('settings', 'get', 'global', 'wifi_on').trim(), data: sh('settings', 'get', 'global', 'mobile_data').trim()};
const videoSkip = process.env.TG_API21_SKIP_VIDEO === 'known-api21-gldma-blocker';
assert.ok(!videoSkip || environment.api === '21');
environment.videoPlayback = videoSkip ? 'BLOCKED: known API21 mediaserver goldfish_dma_write crash; video checks skipped explicitly' : 'required';
writeFileSync(new URL('environment.json', dir), JSON.stringify(environment, null, 2) + '\n');
const notificationPermission = phases.includes('navigation') && Number(environment.api) >= 33
    ? sh('dumpsys', 'package', pkg).split('\n').find(line => line.includes('android.permission.POST_NOTIFICATIONS: granted=')) : null;
if (notificationPermission) writeFileSync(new URL('notification-permission-before.txt', dir), notificationPermission.trim() + '\n');
try {
    if (notificationPermission) sh('pm', 'grant', pkg, 'android.permission.POST_NOTIFICATIONS');
    sh('svc', 'wifi', 'disable'); sh('svc', 'data', 'disable');
    for (const phase of phases) {
        sh('am', 'force-stop', pkg);
        const path = new URL(phase + '-result.txt', dir), fd = openSync(path, 'w');
        try {
            execFileSync(adb, ['-s', serial, 'shell', 'am', 'instrument', '-w', '-e', 'chat', phase, ...(videoSkip && phase === 'business' ? ['-e', 'video', 'known-api21-gldma-blocker'] : []), pkg + '.test/org.telegram.debug.ReadOnlyDialogsCheck'], {stdio: ['ignore', fd, fd], timeout: 180000});
        } finally { closeSync(fd); }
        const result = readFileSync(path, 'utf8');
        assert.match(result, new RegExp('PASS cached chat ' + phase + ':'));
        assert.doesNotMatch(result, /FAIL/);
        if (phase === 'navigation') for (const name of ['signed-out', 'home', 'native']) {
            writeFileSync(new URL('navigation-' + name + '.png', dir), execFileSync(adb, ['-s', serial, 'exec-out', 'run-as', pkg, 'cat', 'files/navigation-' + name + '.png']));
        }
        if (phase === 'fixture') for (const [source, name] of [['cached-chat.png', 'chat.png'], ['cached-chat-keyboard.png', 'keyboard.png']]) {
            writeFileSync(new URL(name, dir), execFileSync(adb, ['-s', serial, 'exec-out', 'run-as', pkg, 'cat', 'files/' + source]));
        }
        if (phase === 'history') for (const name of ['rich', 'image', 'audio', 'history', 'restored']) {
            writeFileSync(new URL('history-' + name + '.png', dir), execFileSync(adb, ['-s', serial, 'exec-out', 'run-as', pkg, 'cat', 'files/history-' + name + '.png']));
        }
        if (phase === 'business') for (const name of ['keyboard', 'send-review', 'submitted', 'image', 'video', 'missing']) {
            writeFileSync(new URL('business-' + name + '.png', dir), execFileSync(adb, ['-s', serial, 'exec-out', 'run-as', pkg, 'cat', 'files/business-' + name + '.png']));
        }
        if (phase === 'transfers') for (const name of ['preview', 'confirm', 'download', 'upload']) {
            writeFileSync(new URL('transfer-' + name + '.png', dir), execFileSync(adb, ['-s', serial, 'exec-out', 'run-as', pkg, 'cat', 'files/transfer-' + name + '.png']));
        }
        if (phase === 'route-a') for (const name of ['folders', 'cloud-chat', 'actions', 'edit', 'forward', 'reactions', 'search', 'delete']) {
            writeFileSync(new URL('route-a-' + name + '.png', dir), execFileSync(adb, ['-s', serial, 'exec-out', 'run-as', pkg, 'cat', 'files/route-a-' + name + '.png']));
        }
        if (phase === 'daily') for (const name of ['global-search', 'global-offline', 'chat-features', 'multi-select']) {
            writeFileSync(new URL('daily-' + name + '.png', dir), execFileSync(adb, ['-s', serial, 'exec-out', 'run-as', pkg, 'cat', 'files/daily-' + name + '.png']));
        }
        if (phase === 'screens') for (const name of ['profile', 'management', 'contacts', 'settings']) {
            writeFileSync(new URL('screens-' + name + '.png', dir), execFileSync(adb, ['-s', serial, 'exec-out', 'run-as', pkg, 'cat', 'files/screens-' + name + '.png']));
        }
        if (phase === 'adaptive') for (const name of ['expanded-empty', 'expanded-chat', 'compact-chat', 'medium-chat']) {
            writeFileSync(new URL('adaptive-' + name + '.png', dir), execFileSync(adb, ['-s', serial, 'exec-out', 'run-as', pkg, 'cat', 'files/adaptive-' + name + '.png']));
        }
        console.log(`PASS API${environment.api} cached chat ${phase}; isolated fixtures, no real send.${videoSkip && phase === 'business' ? ' VIDEO PLAYBACK BLOCKED (not passed).' : ''}`);
    }
} finally {
    if (notificationPermission) {
        sh('pm', notificationPermission.includes('granted=true') ? 'grant' : 'revoke', pkg, 'android.permission.POST_NOTIFICATIONS');
        for (const [flag, token] of [['user-set', 'USER_SET'], ['user-fixed', 'USER_FIXED']])
            sh('pm', notificationPermission.includes(token) ? 'set-permission-flags' : 'clear-permission-flags', pkg, 'android.permission.POST_NOTIFICATIONS', flag);
        writeFileSync(new URL('notification-permission-after.txt', dir), sh('dumpsys', 'package', pkg).split('\n').find(line => line.includes('android.permission.POST_NOTIFICATIONS: granted=')).trim() + '\n');
    }
    sh('svc', 'wifi', environment.wifi === '1' ? 'enable' : 'disable');
    sh('svc', 'data', environment.data === '1' ? 'enable' : 'disable');
    sh('am', 'force-stop', pkg);
    if (phases.includes('navigation')) sh('am', 'start', '-W', '-n', pkg + '/org.telegram.ui.expressive.ExpressiveActivity', '-a', 'android.intent.action.MAIN', '-c', 'android.intent.category.LAUNCHER');
    else sh('am', 'start', '-W', '-n', pkg + '/org.telegram.ui.expressive.ExpressiveActivity', '-a', 'org.telegram.messenger.DEBUG_EXPRESSIVE');
}
