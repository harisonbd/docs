// Pocket Docs shares harisonbd.github.io (and so the browser storage) with other apps. This test fails if:
//   1. the service worker deletes a cache that is not its own (name must start with 'pocketdocs-'), or
//   2. a page or the service worker loads a script from another address.
// Run: node tools/shared-address-test.mjs [folder]     (no folder = this repo). Needs only Node, no packages.
import { readFileSync, readdirSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import vm from 'node:vm';

const ROOT = process.argv[2] || join(dirname(fileURLToPath(import.meta.url)), '..');
const HOME = 'https://harisonbd.github.io/docs/';
const PREFIX = 'pocketdocs-';
const OWN_OLD = ['pocketdocs-v1', 'pocketdocs-v2'];
const OTHER_APPS = ['label-check-v162', 'offer-search-9cb7e86', 'sun-launcher-v136'];

const problems = [];
const isAway = (address) => new URL(address, HOME).origin !== new URL(HOME).origin;

/* ---------- Rule 1: run the real sw.js with fake caches ---------- */
const swCode = readFileSync(join(ROOT, 'sw.js'), 'utf8');
const stored = new Set([...OWN_OLD, ...OTHER_APPS]);
const opened = [], deleted = [], handlers = {};
const swScripts = []; // script addresses the service worker really asked for

class FakeRequest { constructor(url) { this.url = new URL(url, HOME).href; } }
const keepScript = (r) => { const url = new URL(r.url ?? r, HOME).href; if (/\.m?js($|[?#])/.test(url)) swScripts.push(url); };
const fakeCache = { addAll: async (list) => list.forEach(keepScript), add: async (r) => keepScript(r), put: async () => {} };
const sw = {
  URL, console, Request: FakeRequest, location: new URL('sw.js', HOME),
  addEventListener: (type, fn) => (handlers[type] ??= []).push(fn),
  skipWaiting: async () => {}, clients: { claim: async () => {} },
  importScripts: (...urls) => swScripts.push(...urls),
  fetch: async (r) => { keepScript(r); return {}; },
  caches: {
    keys: async () => [...stored],
    open: async (name) => { opened.push(name); stored.add(name); return fakeCache; },
    delete: async (name) => { deleted.push(name); return stored.delete(name); },
  },
};
sw.self = sw;
async function fire(type) {
  const waits = [];
  for (const fn of handlers[type] ?? []) fn({ waitUntil: (p) => waits.push(p) });
  await Promise.all(waits);
  await new Promise((r) => setTimeout(r, 20)); // also catches a delete that nobody waited for
}
vm.runInNewContext(swCode, sw, { filename: 'sw.js' });
await fire('install');
await fire('activate');

const current = opened[0];
if (!current?.startsWith(PREFIX)) problems.push(`Rule 1: this app's own cache is named "${current}"; it must start with "${PREFIX}"`);
if (!stored.has(current)) problems.push(`Rule 1: the cleanup deleted the current cache "${current}"`);
for (const name of deleted) if (!name.startsWith(PREFIX)) problems.push(`Rule 1: the service worker deleted "${name}", a cache of another app`);
for (const name of OWN_OLD) if (stored.has(name)) problems.push(`Rule 1: the old cache "${name}" was not cleaned up`);

/* ---------- Rule 2: no script from another address ---------- */
// The places in code that load a script, when the address is written there as text.
const LOADERS = [
  /\bimport\s*\(\s*(['"`])(.*?)\1/g,                                                   // import('x')
  /(?:^|[;\n])\s*(?:import|export)\b[^'"`;()]*(['"])(.*?)\1/g,                         // import a from 'x'
  /\b(?:importScripts|register|Worker)\s*\(\s*(?:new URL\(\s*)?(['"`])(.*?)\1/g,       // new Worker('x')
  /\.(?:src|workerSrc)\s*=\s*(?:new URL\(\s*)?(['"`])(.*?)\1/g,                        // script.src = 'x'
];
const scriptsInCode = (code) => LOADERS.flatMap((re) => [...code.matchAll(re)].map((m) => m[2]));
const checkAll = (file, addresses) => {
  for (const a of new Set(addresses)) if (isAway(a)) problems.push(`Rule 2: ${file} loads a script from another address: ${a}`);
};
checkAll('sw.js', [...swScripts, ...scriptsInCode(swCode)]);

const attr = (tag, name) => {
  const m = tag.match(new RegExp(`\\s${name}\\s*=\\s*(?:"([^"]*)"|'([^']*)'|([^\\s>]+))`, 'i'));
  return m && (m[1] ?? m[2] ?? m[3]);
};
// The page's own rule for the browser (Content-Security-Policy). It also stops addresses that the code builds while
// it runs, which reading the text can't see. Only these sources are allowed for scripts and workers.
const SAFE = ["'self'", "'none'", "'unsafe-inline'", "'wasm-unsafe-eval'", 'blob:'];
function checkPolicy(file, policy) {
  const rules = {};
  for (const part of (policy ?? '').split(';')) {
    const [name, ...sources] = part.trim().toLowerCase().split(/\s+/);
    if (name) rules[name] ??= sources;
  }
  if (!rules['script-src'] && !rules['default-src']) {
    problems.push(`Rule 2: ${file} has no Content-Security-Policy for scripts before its first script`);
  }
  for (const name of ['default-src', 'script-src', 'script-src-elem', 'child-src', 'worker-src']) {
    for (const s of rules[name] ?? []) if (!SAFE.includes(s)) problems.push(`Rule 2: ${file}: ${name} allows scripts from ${s}`);
  }
}

const pages = readdirSync(ROOT, { recursive: true }).map((f) => String(f).replaceAll('\\', '/'))
  .filter((f) => f.endsWith('.html') && !/(^|\/)(\.git|node_modules|_[^/]*)\//.test(f));
if (!pages.includes('index.html')) problems.push('Rule 2: index.html was not found');
for (const file of pages) {
  const html = readFileSync(join(ROOT, file), 'utf8');
  const found = [];
  let policy, hasScript = false;
  // Comments are matched first, so what is inside them is skipped.
  for (const [tag, code] of html.matchAll(/<!--[\s\S]*?-->|<script\b[^>]*>([\s\S]*?)<\/script\s*>|<(?:meta|link|base)\b[^>]*>/gi)) {
    if (/^<script/i.test(tag)) {
      hasScript = true;
      found.push(attr(tag.slice(0, tag.indexOf('>') + 1), 'src') ?? '', ...scriptsInCode(code));
    } else if (/^<meta/i.test(tag)) {
      if (!hasScript && /content-security-policy$/i.test(attr(tag, 'http-equiv') ?? '')) policy ??= attr(tag, 'content');
    } else if (/^<base/i.test(tag) || /preload/i.test(attr(tag, 'rel') ?? '')) found.push(attr(tag, 'href') ?? '');
  }
  checkAll(file, found);
  if (hasScript) checkPolicy(file, policy);
}

if (problems.length) {
  console.error('FAILED\n- ' + problems.join('\n- '));
  process.exit(1);
}
console.log(`OK 1: deleted only ${deleted.join(', ')}; kept ${[...stored].join(', ')}`);
console.log(`OK 2: no script from another address in sw.js, ${pages.join(', ')}`);
