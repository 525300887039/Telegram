import {execFileSync} from 'node:child_process';
import {mkdirSync, writeFileSync} from 'node:fs';
import assert from 'node:assert/strict';

/**
 * Release / profileable frame-rate and memory benchmark harness (Stage 4.2).
 * Refuses to draw conclusions from debuggable=true packages unless --allow-debug is explicitly passed.
 *
 * Usage:
 *   node docs/design/bench-expressive-perf.mjs <adb> <serial> [pkg] [evidence-dir-url] [--x=<0..1>]
 *
 * --x picks the horizontal swipe position as a fraction of the current screen width (default 0.5). On a
 * multi-pane layout (landscape tablet) the screen centre is the empty detail pane, so point it at the list.
 */
const args = process.argv.slice(2);
const allowDebug = args.includes('--allow-debug');
const xFraction = Number((args.find(a => a.startsWith('--x=')) || '--x=0.5').slice(4));
if (!(xFraction > 0 && xFraction < 1)) throw Error('--x must be a fraction between 0 and 1');
const positional = args.filter(a => !a.startsWith('--'));
const [adb, serial, pkgArg, evidenceDir] = positional;
if (!adb || !serial) {
    throw Error('Usage: node bench-expressive-perf.mjs <adb> <serial> [pkg] [evidence-dir-url] [--allow-debug]');
}
const pkg = pkgArg || 'org.telegram.messenger';
const run = (...a) => execFileSync(adb, ['-s', serial, ...a], {encoding: 'utf8', timeout: 60000});
const sh = (...a) => run('shell', ...a);

const dumpsysPkg = sh('dumpsys', 'package', pkg);
const isDebuggable = /flags=\[[^\]]*\bDEBUGGABLE\b/.test(dumpsysPkg);
if (isDebuggable && !allowDebug) {
    throw Error(`Refusing performance benchmark on debuggable=true package (${pkg}). Install Release or profileable APK, or pass --allow-debug for smoke run only.`);
}

const dir = evidenceDir
    ? new URL(evidenceDir.endsWith('/') ? evidenceDir : evidenceDir + '/')
    : new URL('./evidence/telegram-adaptive-perf/', import.meta.url);
mkdirSync(dir, {recursive: true});

// `wm size` reports the natural (portrait) size; swipes use the current rotation, so prefer the default
// display's current size (e.g. 2560x1600 on a landscape tablet whose physical size is 1600x2560).
const sizeMatch = sh('dumpsys', 'window', 'displays').match(/mDisplayId=0\b[\s\S]*?\bcur=(\d+)x(\d+)/)
    || sh('wm', 'size').match(/(\d+)x(\d+)/);
const width = sizeMatch ? Number(sizeMatch[1]) : 1080;
const height = sizeMatch ? Number(sizeMatch[2]) : 2400;

sh('dumpsys', 'gfxinfo', pkg, 'reset');
const cx = Math.round(width * xFraction);
const yStart = Math.round(height * 0.78);
const yEnd = Math.round(height * 0.25);

for (let i = 0; i < 5; i++) {
    sh('input', 'swipe', String(cx), String(yStart), String(cx), String(yEnd), '180');
    await new Promise(r => setTimeout(r, 350));
    sh('input', 'swipe', String(cx), String(yEnd), String(cx), String(yStart), '180');
    await new Promise(r => setTimeout(r, 350));
}

const gfx = sh('dumpsys', 'gfxinfo', pkg, 'framestats');
const mem = sh('dumpsys', 'meminfo', pkg);

const totalFrames = Number((gfx.match(/Total frames rendered:\s*(\d+)/) || [])[1] || 0);
const jankyFrames = Number((gfx.match(/Janky frames:\s*(\d+)/) || [])[1] || 0);
const p50 = Number((gfx.match(/50th percentile:\s*(\d+)ms/) || [])[1] || 0);
const p90 = Number((gfx.match(/90th percentile:\s*(\d+)ms/) || [])[1] || 0);
const p95 = Number((gfx.match(/95th percentile:\s*(\d+)ms/) || [])[1] || 0);
const jankPct = totalFrames > 0 ? Number(((jankyFrames / totalFrames) * 100).toFixed(2)) : 0;

const javaHeapKb = Number((mem.match(/Java Heap:\s*(\d+)/) || [])[1] || 0);
const graphicsKb = Number((mem.match(/Graphics:\s*(\d+)/) || [])[1] || 0);
const totalPssKb = Number((mem.match(/TOTAL PSS:\s*(\d+)/) || [])[1] || 0);

const summary = {
    serial,
    pkg,
    swipe: {width, height, x: cx, yStart, yEnd},
    api: sh('getprop', 'ro.build.version.sdk').trim(),
    debuggable: isDebuggable,
    totalFrames,
    jankyFrames,
    jankPct,
    p50Ms: p50,
    p90Ms: p90,
    p95Ms: p95,
    javaHeapKb,
    graphicsKb,
    totalPssKb,
    gates: {
        p50Pass: p50 <= 10,
        p90Pass: p90 <= 16.6,
        p95Pass: p95 <= 22,
        jankPass: jankPct < 5
    }
};

writeFileSync(new URL('perf-summary.json', dir), JSON.stringify(summary, null, 2) + '\n');
writeFileSync(new URL('gfxinfo.txt', dir), gfx);
writeFileSync(new URL('meminfo.txt', dir), mem);
console.log(JSON.stringify(summary, null, 2));
// A run whose swipes missed every scrollable surface renders no frames and would otherwise pass silently.
assert.ok(totalFrames > 0, `No frames rendered during the swipes at x=${cx} on ${width}x${height}: wrong orientation or --x?`);
if (!isDebuggable && totalFrames > 0) {
    assert.ok(summary.gates.p90Pass && summary.gates.p95Pass && summary.gates.jankPass,
        `Performance gate failed: P90=${p90}ms, P95=${p95}ms, jank=${jankPct}%`);
}
