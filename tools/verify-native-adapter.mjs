import { cp, mkdir, readFile, readdir, rm, stat, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFileSync } from 'node:child_process';
import assert from 'node:assert/strict';
const android = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const repo = path.resolve(process.env.BJTU_EXTENSION_ROOT || path.join(android, '../../.crx/BJTU-course-assistant'));
const build = path.join(android, 'app/build/native-adapter');
const input = path.join(build, 'extension');
const archiveIndex = process.argv.indexOf('--archive');
const archive = archiveIndex < 0 ? null : path.resolve(process.argv[archiveIndex + 1]);
await rm(build, { recursive: true, force: true });
await mkdir(archive ? build : input, { recursive: true });
const excluded = new Set(['node_modules', 'build', '.git', '.gradle', '.idea', 'external']);
const excludedFiles = new Set(['bridge.json', 'package-lock.json', 'account-upload.js', 'android-webview-loader.js', 'omnibox.js']);
const filter = async source => !excluded.has(path.basename(source)) && !excludedFiles.has(path.basename(source))
  && ((await stat(source)).isDirectory() || /\.(?:html?|js|mjs|css|json|svg|png|jpe?g|gif|ico|webp|webm|mp[34]|woff2?|ttf|wasm|onnx|gz)$/i.test(source));
if (!archive) {
  for (const dir of ['_locales','app','background','cache','core','icons','options','popup','QR','UI', ...['ve','sso','academic','mail','captcha','chatroom','ecard'].map(id => `modules/${id}`)])
    await cp(path.join(repo, dir), path.join(input, dir), { recursive: true, filter });
  await cp(path.join(repo, 'manifest.json'), path.join(input, 'manifest.json'));
  await cp(path.join(android, 'webview'), path.join(input, 'android'), { recursive: true });
}
const patches = JSON.parse(await readFile(path.join(android, 'adapter/patches.json'), 'utf8'));
const patchFile = path.join(build, 'patches.tsv');
await writeFile(patchFile, patches.map(row => row.map(s => Buffer.from(s).toString('base64')).join('\t')).join('\n'));
const javaRoot = path.join(android, 'app/src/main/java/cn/bjtu/courseassistant');
const java = command => process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', command + (process.platform === 'win32' ? '.exe' : '')) : command;
execFileSync(java('javac'), ['-encoding','UTF-8','-d',build, ...['ExtensionAdapter.java','ExtensionArchive.java'].map(file => path.join(javaRoot,file)),path.join(android,'tools/AdapterHarness.java')],{stdio:'inherit'});
execFileSync(java('java'), ['-cp',build,'cn.bjtu.courseassistant.AdapterHarness',input,patchFile, ...(archive ? [archive,path.join(android,'webview')] : [])],{stdio:'inherit'});
let count = 0;
const reference = path.join(android, 'app/build/generated/extension-assets/extension');
async function compare(dir) {
  for (const entry of await readdir(dir, { withFileTypes:true })) {
    const file = path.join(dir,entry.name);
    if (entry.isDirectory()) { await compare(file); continue; }
    const relative = path.relative(input,file);
    if (relative === 'manifest.json') continue;
    const a = await readFile(file), b = await readFile(path.join(reference,relative));
    if (/\.(?:js|html?|css|json|mjs)$/i.test(file)) assert.equal(a.toString().replaceAll('\r\n','\n'), b.toString().replaceAll('\r\n','\n'),relative);
    else assert.ok(a.equals(b),relative);
    count++;
  }
}
if (!archive) {
  await compare(input);
  console.log(`Native/reference adapters match: ${count} files`);
} else console.log(`Downloaded ZIP adapted by native Java code: ${input}`);
