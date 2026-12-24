import { cp, mkdir, readFile, readdir, rm, stat, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const androidRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const root = path.resolve(process.env.BJTU_EXTENSION_ROOT || path.join(androidRoot, '../../.crx/BJTU-course-assistant'));
const destination = path.resolve(process.argv[2] || path.join(androidRoot, 'app/build/generated/extension-assets'));
const relative = path.relative(path.join(androidRoot, 'app/build'), destination);
if (!relative || relative.startsWith('..') || path.isAbsolute(relative)) throw new Error('输出必须在 android-app/app/build 的子目录中');
const extension = path.join(destination, 'extension');
const selected = ['ve', 'sso', 'academic', 'mail', 'captcha', 'chatroom', 'ecard'];
const excluded = new Set(['node_modules', 'build', '.git', '.gradle', '.idea', 'external']);
const excludedFiles = new Set(['bridge.json', 'package-lock.json', 'account-upload.js', 'android-webview-loader.js', 'omnibox.js']);
const allowed = /\.(?:html?|js|mjs|css|json|svg|png|jpe?g|gif|ico|webp|webm|mp[34]|woff2?|ttf|wasm|onnx|gz)$/i;
await rm(destination, { recursive: true, force: true });
await mkdir(extension, { recursive: true });
const copyOptions = { recursive: true, filter: async source => {
  if (excluded.has(path.basename(source)) || excludedFiles.has(path.basename(source))) return false;
  return (await stat(source)).isDirectory() || allowed.test(source);
} };
for (const dir of ['_locales', 'app', 'background', 'cache', 'core', 'icons', 'options', 'popup', 'QR', 'UI']) {
  await cp(path.join(root, dir), path.join(extension, dir), copyOptions);
}
for (const module of selected) await cp(path.join(root, 'modules', module), path.join(extension, 'modules', module), copyOptions);
await cp(path.join(androidRoot, 'webview'), path.join(extension, 'android'), { recursive: true });
const manifest = JSON.parse(await readFile(path.join(root, 'manifest.json'), 'utf8'));
manifest.androidModules = selected;
await writeFile(path.join(extension, 'manifest.json'), JSON.stringify(manifest, null, 2));

// Transform only the Android copy. Shared extension sources remain read-only.
const source = (await readFile(path.join(root, 'background/background.js'), 'utf8'))
  .replace(/const OPTIONAL_CONTENT_SCRIPTS = \[[\s\S]*?\n\];/, 'const OPTIONAL_CONTENT_SCRIPTS = [];');
const imports = /^(?:(const (\w+) = )|(if \((\w+)\) ))?(tryImportModuleScripts|importScripts)\(([\s\S]*?)\);/gm;
const scripts = ['<script src="runtime.js"></script>', '<script src="../core/offscreen-manager.js"></script>'];
const flags = new Map();
let cursor = 0, part = 0;
async function segment(text) {
  if (!text.trim()) return;
  const name = `background-${part++}.js`;
  await writeFile(path.join(extension, 'android', name), text);
  scripts.push(`<script src="${name}"></script>`);
}
for (const match of source.matchAll(imports)) {
  await segment(source.slice(cursor, match.index));
  const files = [...match[6].matchAll(/['"]([^'"]+)['"]/g)].map(m => path.posix.normalize(`background/${m[1]}`));
  const exists = await Promise.all(files.map(file => stat(path.join(extension, file)).then(() => true, () => false)));
  const ready = exists.every(Boolean) && (!match[4] || flags.get(match[4]) === true);
  if (ready) for (const file of files) scripts.push(`<script src="../${file}"></script>`);
  if (match[2]) { flags.set(match[2], ready); await segment(`const ${match[2]} = ${ready};`); }
  cursor = match.index + match[0].length;
}
await segment(source.slice(cursor));
scripts.push('<script src="background-start.js"></script>');
await writeFile(path.join(extension, 'android/background.html'), `<!doctype html><html><head><meta charset="utf-8"></head><body>${scripts.join('\n')}</body></html>`);
async function adapt(dir) {
  for (const item of await readdir(dir, { withFileTypes: true })) {
    const file = path.join(dir, item.name);
    if (item.isDirectory()) await adapt(file);
    else if (/\.html?$/i.test(item.name) && file !== path.join(extension, 'android/background.html')) {
      const base = path.relative(path.dirname(file), path.join(extension, 'android')).replaceAll('\\', '/');
      let html = await readFile(file, 'utf8');
      html = html.replace(/<script\b[^>]*\bsrc=["'][^"']*(?:android-webview-loader|api-loader|qwen-app-loader|updater-loader|modules\/updater\/(?:filesystem|directory-permission)|toolbar-pin)\.js["'][^>]*>\s*<\/script>/gi, '');
      html = html.replace(/<head\b[^>]*>/i, tag => `${tag}\n<script src="${base}/runtime.js"></script>\n<link rel="stylesheet" href="${base}/mobile.css">\n<script defer src="${base}/mobile.js"></script>`);
      await writeFile(file, html);
    }
  }
}
await adapt(extension);
// Fail the APK build if the Android-only bootstrap stops being injected first.
const appHtml = await readFile(path.join(extension, 'app/app.html'), 'utf8');
if (appHtml.includes('android-webview-loader.js')
    || !/<head\b[^>]*>\s*<script src="\.\.\/android\/runtime\.js"><\/script>/i.test(appHtml)) {
  throw new Error('Android app.html 运行时注入失效');
}
async function patchCopy(relative, before, after) {
  const file = path.join(extension, relative);
  const code = (await readFile(file, 'utf8')).replaceAll('\r\n', '\n');
  if (!code.includes(before) && relative === 'modules/chatroom/background-mode.js' && code.includes(after)) return;
  if (!code.includes(before)) throw new Error(`Android 补丁失效：${relative}`);
  await writeFile(file, code.replace(before, after));
}
const patches = JSON.parse(await readFile(path.join(androidRoot, 'adapter/patches.json'), 'utf8'));
for (const entry of patches) await patchCopy(...entry);
// Keep the desktop split/focus implementation; adapt only its input events to touch.
const appFile = path.join(extension, 'app/app.js');
let appCode = await readFile(appFile, 'utf8');
const splitStart = appCode.indexOf('function setupRightColumnResizer()');
const splitEnd = appCode.indexOf('\nfunction ', splitStart + 1);
if (splitStart < 0 || splitEnd < 0) throw new Error('Android 分栏补丁失效：找不到原有分栏函数');
let splitCode = appCode.slice(splitStart, splitEnd)
  .replaceAll("'mousedown'", "'pointerdown'").replaceAll("'mousemove'", "'pointermove'").replaceAll("'mouseup'", "'pointerup'")
  .replace("window.addEventListener('pointerup', onUp);", "window.addEventListener('pointerup', onUp);\n    window.addEventListener('pointercancel', onUp);")
  .replace("window.removeEventListener('pointerup', onUp);", "window.removeEventListener('pointerup', onUp);\n    window.removeEventListener('pointercancel', onUp);");
appCode = appCode.slice(0, splitStart) + splitCode + appCode.slice(splitEnd);
await writeFile(appFile, appCode);
const registry = path.join(extension, 'core/module-registry.js');
await writeFile(registry, (await readFile(registry, 'utf8')).replaceAll("typeof document !== 'undefined'", "typeof document !== 'undefined' && !globalThis.BJTU_ANDROID_BACKGROUND")
  .replace('if (!MODULES[id]) return false;', `if (!MODULES[id] || !${JSON.stringify(selected)}.includes(id)) return false;`));
for (const file of await readdir(path.join(extension, 'android'))) {
  if (!/^background-\d+\.js$/.test(file)) continue;
  const p = path.join(extension, 'android', file);
  await writeFile(p, (await readFile(p, 'utf8')).replace("if (details.reason === 'install')", "if (false && details.reason === 'install')"));
}
console.log(`WebView Android 副本 ${manifest.version}：${selected.join(', ')} → ${extension}`);
