#!/usr/bin/env node
/**
 * Cross-module Release R8 Symbol Audit for Expressive UI.
 *
 * Verifies that `:TMessagesProj` Release R8 shrinking never strips any class, method, or field
 * referenced by `:TMessagesProj_App`'s `org.telegram.ui.expressive.*` bytecode, and that all
 * reflective bridge entry points have matching ProGuard `-keep` rules.
 *
 * Usage (after `:TMessagesProj_App:assembleAfatRelease`):
 *   node docs/design/check-r8-cross-module-symbols.mjs
 */

import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';

const ROOT = process.cwd();
const variantIdx = process.argv.indexOf('--variant');
const requestedVariant = variantIdx >= 0 && process.argv[variantIdx + 1] ? process.argv[variantIdx + 1] : null;
const APP_BUILD = path.join(ROOT, 'TMessagesProj_App', 'build');
// AGP's built-in Kotlin writes to intermediates/built_in_kotlinc. tmp/kotlin-classes is the old Kotlin Gradle
// plugin location and keeps classes from whatever build last used that toolchain, so it can be stale.
function kotlinClassesRoot(variant) {
  const task = `compile${variant.charAt(0).toUpperCase() + variant.slice(1)}Kotlin`;
  const candidates = [
    path.join(APP_BUILD, 'intermediates', 'built_in_kotlinc', variant, task, 'classes'),
    path.join(APP_BUILD, 'tmp', 'kotlin-classes', variant),
  ];
  return candidates.find((dir) => fs.existsSync(dir)) ?? candidates[0];
}
const VARIANT = requestedVariant
  || (fs.existsSync(kotlinClassesRoot('arm64Release')) ? 'arm64Release' : 'afatRelease');
const EXPRESSIVE_CLASSES_DIR = path.join(
  kotlinClassesRoot(VARIANT),
  'org',
  'telegram',
  'ui',
  'expressive'
);
const SHRUNK_JAR = path.join(
  ROOT,
  'TMessagesProj',
  'build',
  'intermediates',
  'runtime_library_classes_jar',
  'release',
  'bundleLibRuntimeToJarRelease',
  'classes.jar'
);
const UNSHRUNK_JAR = path.join(
  ROOT,
  'TMessagesProj',
  'build',
  'intermediates',
  'compile_library_classes_jar',
  'release',
  'bundleLibCompileToJarRelease',
  'classes.jar'
);
const PROGUARD_FILE = path.join(ROOT, 'TMessagesProj', 'proguard-rules.pro');

function execTool(cmd, args) {
  return execFileSync(cmd, args, {
    encoding: 'utf8',
    maxBuffer: 64 * 1024 * 1024,
    stdio: ['ignore', 'pipe', 'pipe'],
  });
}

function listClassFiles(dir) {
  const out = [];
  if (!fs.existsSync(dir)) return out;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) out.push(...listClassFiles(full));
    else if (entry.isFile() && entry.name.endsWith('.class')) out.push(full);
  }
  return out;
}

function listJarClasses(jarPath) {
  const output = execTool('jar', ['tf', jarPath]);
  const set = new Set();
  for (const line of output.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (trimmed.endsWith('.class')) {
      set.add(trimmed.slice(0, -'.class'.length));
    }
  }
  return set;
}

function extractExpressiveRefs(classFiles) {
  const classRefs = new Set();
  const memberRefs = new Map(); // className -> Set<`${name}:${desc}`>
  const BATCH = 40;
  for (let i = 0; i < classFiles.length; i += BATCH) {
    const chunk = classFiles.slice(i, i + BATCH);
    const out = execTool('javap', ['-v', ...chunk]);
    for (const line of out.split(/\r?\n/)) {
      // Match Methodref / InterfaceMethodref / Fieldref comments emitted by javap -v:
      // e.g. #12 = Methodref #3.#4 // org/telegram/ui/LaunchActivity.isExpressiveHomeAllowed:(Lorg/telegram/ui/ActionBar/BaseFragment;)Z
      const m = line.match(
        /=\s+(Methodref|InterfaceMethodref|Fieldref)\s+#\d+\.#\d+\s+\/\/\s+([^.\s]+)\.("?<init>"?|"[^"]+"|[^:\s]+):(\S+)/
      );
      if (m) {
        const owner = m[2];
        const rawName = m[3].replace(/^"|"$/g, '');
        const desc = m[4];
        if (owner.startsWith('org/telegram/') && !owner.startsWith('org/telegram/ui/expressive/')) {
          classRefs.add(owner);
          if (!memberRefs.has(owner)) memberRefs.set(owner, new Set());
          memberRefs.get(owner).add(`${rawName}:${desc}`);
        }
        continue;
      }
      const cm = line.match(/=\s+Class\s+#\d+\s+\/\/\s+(org\/telegram\/[^\s;]+)/);
      if (cm) {
        const owner = cm[1];
        if (!owner.startsWith('org/telegram/ui/expressive/')) {
          classRefs.add(owner);
        }
      }
    }
  }
  return { classRefs, memberRefs };
}

function stripBalancedAngles(str) {
  let out = '';
  let depth = 0;
  for (const ch of str) {
    if (ch === '<') depth++;
    else if (ch === '>') depth = Math.max(0, depth - 1);
    else if (depth === 0) out += ch;
  }
  return out;
}

function inspectJarClassMembers(jarPath, classNames) {
  const membersByClass = new Map(); // className -> { members: Set<name:desc>, parents: string[] }
  const unique = [...new Set(classNames)];
  const BATCH = 60;
  for (let i = 0; i < unique.length; i += BATCH) {
    const chunk = unique.slice(i, i + BATCH).map((c) => c.replace(/\//g, '.'));
    const out = execTool('javap', ['-p', '-s', '-cp', jarPath, ...chunk]);
    let currentClass = null;
    let pendingName = null;
    let isCtor = false;
    for (const line of out.split(/\r?\n/)) {
      const headerLine = !line.startsWith(' ') && line.trimEnd().endsWith('{') ? stripBalancedAngles(line) : null;
      const header = headerLine?.match(
        /\b(?:class|interface|enum)\s+([a-zA-Z0-9_$.]+)(?:\s+extends\s+([^{]+?))?(?:\s+implements\s+([^{]+?))?\s*\{/
      );
      if (header) {
        currentClass = header[1].replace(/\./g, '/');
        const parents = [];
        for (const group of [header[2], header[3]]) {
          if (!group) continue;
          for (const raw of group.split(',')) {
            const cleaned = raw.trim().replace(/<.*>/g, '').trim();
            if (cleaned && cleaned !== 'java.lang.Object') {
              parents.push(cleaned.replace(/\./g, '/'));
            }
          }
        }
        membersByClass.set(currentClass, { members: new Set(), parents });
        pendingName = null;
        isCtor = false;
        continue;
      }
      if (!currentClass) continue;
      const sig = line.match(/^\s+descriptor:\s+(\S+)/);
      if (sig && pendingName) {
        const desc = sig[1];
        membersByClass.get(currentClass).members.add(`${isCtor ? '<init>' : pendingName}:${desc}`);
        pendingName = null;
        isCtor = false;
        continue;
      }
      const trimmed = line.trim();
      if (!trimmed || trimmed === '}' || trimmed.startsWith('Compiled from') || trimmed.startsWith('static {}')) {
        continue;
      }
      // Method or constructor declaration
      const methodDecl = trimmed.match(/([a-zA-Z0-9_$.]+)\s*\([^)]*\)(?:\s+throws\s+[^;]+)?;/);
      if (methodDecl) {
        const candidate = methodDecl[1];
        const simpleCurrent = currentClass.replace(/\//g, '.');
        isCtor = candidate === simpleCurrent || candidate === simpleCurrent.split('.').pop();
        pendingName = candidate;
        continue;
      }
      // Field declaration
      const fieldDecl = trimmed.match(/\s([a-zA-Z0-9_$]+);$/);
      if (fieldDecl) {
        isCtor = false;
        pendingName = fieldDecl[1];
      }
    }
  }
  return membersByClass;
}

function verifyReflectiveBridge() {
  const pg = fs.readFileSync(PROGUARD_FILE, 'utf8');
  const requiredKeepTokens = [
    '-keep class org.telegram.ui.expressive.ExpressiveActivity',
    '-keep class org.telegram.tgnet.**',
    '-keep class org.telegram.messenger.browser.**',
  ];
  const missingKeep = requiredKeepTokens.filter((tok) => !pg.includes(tok));
  if (missingKeep.length > 0) {
    throw new Error(`Missing ProGuard -keep rules in TMessagesProj/proguard-rules.pro:\n  - ${missingKeep.join('\n  - ')}`);
  }

  const activityClass = path.join(EXPRESSIVE_CLASSES_DIR, 'ExpressiveActivity.class');
  if (!fs.existsSync(activityClass)) {
    throw new Error(`Compiled standalone host class not found: ${activityClass}`);
  }

  const entryMembers = inspectJarClassMembers(SHRUNK_JAR, ['org/telegram/messenger/ExpressiveEntryIntent']);
  const entryInfo = entryMembers.get('org/telegram/messenger/ExpressiveEntryIntent');
  const expectedEntrySigs = [
    'createMainIntent:(Landroid/content/Context;)Landroid/content/Intent;',
    'getMainActivityClass:()Ljava/lang/Class;',
  ];
  if (!entryInfo) {
    throw new Error('ExpressiveEntryIntent missing from shrunk TMessagesProj jar');
  }
  for (const sig of expectedEntrySigs) {
    if (!entryInfo.members.has(sig)) {
      throw new Error(`ExpressiveEntryIntent stripped expected member in shrunk jar: ${sig}`);
    }
  }
  return expectedEntrySigs.length + 1;
}

function main() {
  for (const [label, p] of [
    ['Expressive release classes dir', EXPRESSIVE_CLASSES_DIR],
    ['Shrunk TMessagesProj classes.jar', SHRUNK_JAR],
    ['Unshrunk TMessagesProj classes.jar', UNSHRUNK_JAR],
    ['ProGuard rules', PROGUARD_FILE],
  ]) {
    if (!fs.existsSync(p)) {
      console.error(`ERROR: ${label} not found at ${p}. Run :TMessagesProj_App:assemble${VARIANT.charAt(0).toUpperCase() + VARIANT.slice(1)} first.`);
      process.exit(1);
    }
  }

  const bridgeSigCount = verifyReflectiveBridge();

  const classFiles = listClassFiles(EXPRESSIVE_CLASSES_DIR);
  if (classFiles.length === 0) {
    console.error(`ERROR: No .class files found under ${EXPRESSIVE_CLASSES_DIR}`);
    process.exit(1);
  }

  const shrunkClasses = listJarClasses(SHRUNK_JAR);
  const unshrunkClasses = listJarClasses(UNSHRUNK_JAR);
  const { classRefs, memberRefs } = extractExpressiveRefs(classFiles);

  // Only audit classes that belong to `:TMessagesProj` (present in unshrunk jar).
  // Ignore pure Java outer-container classes (e.g. TL_forum) that appear only in InnerClasses
  // metadata with no direct member refs when their inner classes (TL_forum$*) remain in the shrunk jar.
  const libClassRefs = [...classRefs].filter((c) => unshrunkClasses.has(c));
  const missingClasses = libClassRefs.filter((c) => {
    if (shrunkClasses.has(c)) return false;
    const hasDirectMembers = (memberRefs.get(c)?.size ?? 0) > 0;
    if (hasDirectMembers) return true;
    const prefix = `${c}$`;
    const hasShrunkInner = [...shrunkClasses].some((sc) => sc.startsWith(prefix));
    return !hasShrunkInner;
  });

  // Build inheritance-aware member table for all referenced library classes + their superclasses/interfaces in shrunk jar.
  const toInspect = new Set(libClassRefs.filter((c) => shrunkClasses.has(c)));
  const inspected = new Map();
  while (toInspect.size > 0) {
    const batch = [...toInspect].filter((c) => !inspected.has(c));
    toInspect.clear();
    if (batch.length === 0) break;
    const partial = inspectJarClassMembers(SHRUNK_JAR, batch);
    for (const [cls, info] of partial.entries()) {
      inspected.set(cls, info);
      for (const parent of info.parents) {
        if (shrunkClasses.has(parent) && !inspected.has(parent)) {
          toInspect.add(parent);
        }
      }
    }
  }

  function hasMemberInHierarchy(cls, memberSig, visited = new Set()) {
    if (visited.has(cls)) return false;
    visited.add(cls);
    const info = inspected.get(cls);
    if (!info) return false;
    if (info.members.has(memberSig)) return true;
    for (const parent of info.parents) {
      if (shrunkClasses.has(parent)) {
        if (hasMemberInHierarchy(parent, memberSig, visited)) return true;
      } else {
        // Inherited from Android SDK / JDK / third-party dependency outside TMessagesProj jar.
        return true;
      }
    }
    return false;
  }

  let checkedMemberCount = 0;
  const missingMembers = [];
  for (const [owner, sigs] of memberRefs.entries()) {
    if (!unshrunkClasses.has(owner) || !shrunkClasses.has(owner)) continue;
    for (const sig of sigs) {
      checkedMemberCount++;
      // Object methods like clone/toString/equals/hashCode/getClass are always available from java.lang.Object.
      if (
        sig === 'toString:()Ljava/lang/String;' ||
        sig === 'equals:(Ljava/lang/Object;)Z' ||
        sig === 'hashCode:()I' ||
        sig === 'getClass:()Ljava/lang/Class;' ||
        sig === 'clone:()Ljava/lang/Object;'
      ) {
        continue;
      }
      if (!hasMemberInHierarchy(owner, sig)) {
        missingMembers.push(`${owner}.${sig}`);
      }
    }
  }

  if (missingClasses.length > 0 || missingMembers.length > 0) {
    console.error('FAILED: R8 stripped cross-module symbols required by Expressive UI!');
    if (missingClasses.length > 0) {
      console.error(`Missing classes (${missingClasses.length}):`);
      for (const c of missingClasses) console.error(`  - ${c}`);
    }
    if (missingMembers.length > 0) {
      console.error(`Missing members (${missingMembers.length}):`);
      for (const m of missingMembers) console.error(`  - ${m}`);
    }
    process.exit(1);
  }

  console.log(
    `OK: Audited ${classFiles.length} Expressive .class files (${path.relative(ROOT, EXPRESSIVE_CLASSES_DIR)}) -> ${libClassRefs.length} TMessagesProj classes, ${checkedMemberCount} member refs, ${bridgeSigCount} reflective bridge signatures: 0 stripped symbols.`
  );
}

main();
