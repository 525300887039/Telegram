#!/usr/bin/env node
/**
 * Finds methods that Android refuses to run because they are too large.
 *
 * Where a method with parameters needs more than 255 registers, D8 and R8 mix up its last parameters. ART then rejects
 * the whole class, and the app crashes as soon as the class is used. Neither the build nor the unit tests notice, and a
 * release can be affected where the debug build is not, because R8 inlines.
 *
 * Usage:
 *   node docs/design/check-dex-registers.mjs TMessagesProj_App/build/outputs/apk/arm64/release/app.apk [more APKs]
 */

import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';

const LIMIT = 255;

/** The classes*.dex files of an APK. */
function dexFiles(apk) {
  const zip = fs.readFileSync(apk);
  const end = zip.lastIndexOf(Buffer.from([0x50, 0x4b, 5, 6]));
  if (end < 0) throw new Error(apk + ' is no APK');
  const files = [];
  let at = zip.readUInt32LE(end + 16);
  for (let left = zip.readUInt16LE(end + 10); left > 0; left--) {
    const nameLength = zip.readUInt16LE(at + 28);
    const name = zip.toString('utf8', at + 46, at + 46 + nameLength);
    if (/^classes\d*\.dex$/.test(name)) {
      const local = zip.readUInt32LE(at + 42);
      const start = local + 30 + zip.readUInt16LE(local + 26) + zip.readUInt16LE(local + 28);
      const data = zip.subarray(start, start + zip.readUInt32LE(at + 20));
      files.push({ name, dex: zip.readUInt16LE(at + 10) === 0 ? data : zlib.inflateRawSync(data) });
    }
    at += 46 + nameLength + zip.readUInt16LE(at + 30) + zip.readUInt16LE(at + 32);
  }
  return files;
}

/** Every method with code: its class, its name, and how many registers it takes, of which some are parameters. */
function* methods(dex) {
  let at = 0;
  const uleb = () => {
    let value = 0;
    for (let shift = 0; ; shift += 7) {
      const byte = dex[at++];
      value |= (byte & 0x7f) << shift;
      if (byte < 0x80) return value >>> 0;
    }
  };
  const string = (index) => {
    at = dex.readUInt32LE(dex.readUInt32LE(0x3c) + index * 4);
    uleb();
    return dex.toString('utf8', at, dex.indexOf(0, at));
  };
  const type = (index) => string(dex.readUInt32LE(dex.readUInt32LE(0x44) + index * 4));
  const methodIds = dex.readUInt32LE(0x5c);
  const classDefs = dex.readUInt32LE(0x64);
  for (let i = 0; i < dex.readUInt32LE(0x60); i++) {
    const data = dex.readUInt32LE(classDefs + i * 32 + 24);
    if (data === 0) continue;
    at = data;
    const [fields, moreFields, direct, virtual] = [uleb(), uleb(), uleb(), uleb()];
    for (let field = 0; field < fields + moreFields; field++) { uleb(); uleb(); }
    for (const count of [direct, virtual]) {
      let id = 0;
      for (let method = 0; method < count; method++) {
        id += uleb();
        uleb();
        const code = uleb();
        if (code === 0) continue;
        const next = at;
        const entry = methodIds + id * 8;
        yield {
          registers: dex.readUInt16LE(code),
          parameters: dex.readUInt16LE(code + 2),
          get owner() { return type(dex.readUInt16LE(entry)).replace(/^L|;$/g, '').replaceAll('/', '.'); },
          get name() { return string(dex.readUInt32LE(entry + 4)); }
        };
        at = next;
      }
    }
  }
}

/** The names that classes had before R8. */
function originalNames(apk) {
  const [abi, type] = path.resolve(apk).split(path.sep).slice(-3);
  const mapping = path.resolve(path.dirname(apk), '..', '..', '..', 'mapping', abi + type[0].toUpperCase() + type.slice(1), 'mapping.txt');
  if (!fs.existsSync(mapping)) return new Map();
  return new Map([...fs.readFileSync(mapping, 'utf8').matchAll(/^(\S+) -> (\S+):$/gm)].map(([, name, short]) => [short, name]));
}

const apks = process.argv.slice(2);
if (apks.length === 0) {
  console.error('Usage: node docs/design/check-dex-registers.mjs <app.apk> [more APKs]');
  process.exit(2);
}
for (const apk of apks) {
  const names = originalNames(apk);
  const found = dexFiles(apk).flatMap(({ name, dex }) => [...methods(dex)].filter((method) => method.parameters > 0)
    .map((method) => ({ registers: method.registers, method, file: name }))).sort((a, b) => b.registers - a.registers);
  const title = ({ registers, method, file }) => {
    const owner = method.owner;
    return registers + ' registers: ' + (names.get(owner) ?? owner) + ', method ' + method.name + ' (' + file + ')';
  };
  const tooLarge = found.filter(({ registers }) => registers > LIMIT);
  if (tooLarge.length > 0) {
    console.error('FAILED ' + apk + ': more than ' + LIMIT + ' registers\n  ' + tooLarge.map(title).join('\n  '));
    process.exitCode = 1;
  } else {
    console.log('OK: ' + apk + ', ' + found.length + ' methods. The largest one has ' + title(found[0]));
  }
}
