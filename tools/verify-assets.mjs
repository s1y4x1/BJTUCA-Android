import { readFile, readdir, stat } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import vm from 'node:vm';
import { execFileSync } from 'node:child_process';
import assert from 'node:assert/strict';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const assets = process.env.ANDROID_EXTENSION_FIXTURE || path.join(root, 'app/build/generated/extension-assets/extension');
let count = 0;
async function walk(dir) {
  for (const item of await readdir(dir, { withFileTypes: true })) {
    const file = path.join(dir, item.name);
    if (item.isDirectory()) await walk(file);
    else if (file.endsWith('.js')) {
      const source = await readFile(file, 'utf8');
      if (/^\s*(?:export\s|import\s)/m.test(source)) {
        execFileSync(process.execPath, ['--input-type=module', '--check'], { input: source });
      } else new vm.Script(source, { filename: file });
      count++;
    } else if (/\.html?$/.test(file)) {
      const html = await readFile(file, 'utf8');
      assert.ok(!html.includes('android-webview-loader.js'), `Removed loader referenced in ${file}`);
      for (const [, src] of html.matchAll(/<script\b[^>]*\bsrc=["']([^"']+)["']/gi)) {
        if (/^(?:https?:|data:|blob:)/.test(src)) continue;
        const target = path.resolve(path.dirname(file), src.split('?')[0]);
        assert.ok((await stat(target)).isFile(), `Missing script ${src} in ${file}`);
      }
    }
  }
}
await walk(assets);
const manifest = JSON.parse(await readFile(path.join(assets, 'manifest.json'), 'utf8'));
for (const id of ['MJ', 'api', 'qwen', 'local-bridge', 'updater', 'ykt', 'mrjzy', 'jlgj', 'mooc', 'xuetangx'])
  await assert.rejects(stat(path.join(assets, 'modules', id)), { code: 'ENOENT' });
const background = (await readdir(path.join(assets, 'android'))).filter(f => /^background-\d+\.js$/.test(f));
for (const file of background) assert.ok(!(await readFile(path.join(assets, 'android', file), 'utf8')).includes("id: 'bjtu-ve-login-overlay'"));
console.log(`Android 副本验证通过：${manifest.version}，${count} 个 JavaScript 文件，所有 HTML 脚本引用存在`);
