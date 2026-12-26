import { createRequire } from 'node:module';
import { readFile, mkdir } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import assert from 'node:assert/strict';

const require = createRequire(import.meta.url);
let playwright;
try { playwright = require('playwright'); }
catch { if (!process.env.PLAYWRIGHT_MODULE) throw new Error('请设置 PLAYWRIGHT_MODULE，或在 android-app 内安装 playwright'); playwright = require(process.env.PLAYWRIGHT_MODULE); }
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const assets = process.env.ANDROID_EXTENSION_FIXTURE || path.join(root, 'app/build/generated/extension-assets/extension');
const origin = 'https://bjtu-app.local';
const manifest = JSON.parse(await readFile(path.join(assets, 'manifest.json'), 'utf8'));
const browser = await playwright.chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'msedge', headless: true });
const context = await browser.newContext({ viewport: { width: 390, height: 844 }, hasTouch: true });
const pages = new Map(), storage = { local: { platformEnabled: { ve: true }, casLoginPlatform: 'SSO', groupExtensionTabsEnabled: false,
  accountListInitializationSkipped: true, mailEnabled: true, academicSystemEnabled: true }, session: {}, sync: {} };
const messages = new Map(); const alarms = new Map(); const rules = new Map();
const nativeErrors = [], pageErrors = [], requests = [];
let key = 0;
let fixtureMode = false;
let nativeSystem = { dark: false, animationScale: 1 }, clipboardEntries = [], clipboardText = '';
const replyBodies = new Map();
const bodies = new Map();
function gbkBuffer(text) {
  const decoder = new TextDecoder('gbk'), output = [];
  for (const ch of text) {
    if (ch.charCodeAt(0) < 128) { output.push(ch.charCodeAt(0)); continue; }
    let found = false;
    outer: for (let hi = 0x81; hi <= 0xfe; hi++) for (let lo = 0x40; lo <= 0xfe; lo++) {
      if (lo !== 0x7f && decoder.decode(Uint8Array.of(hi, lo)) === ch) { output.push(hi, lo); found = true; break outer; }
    }
    if (!found) throw new Error(`GBK fixture encoding failed: ${ch}`);
  }
  return Buffer.from(output);
}
async function deliver(page, packet) { if (!page || page.isClosed()) return; try { await page.evaluate(packet => globalThis.__androidReceive?.(packet), packet); } catch (error) { if (!String(error?.message || error).includes('closed')) throw error; } }
async function broadcast(name, args) { for (const page of pages.values()) await deliver(page, { type: 'event', name, args }); }
await context.route('**/*', async route => {
  const url = new URL(route.request().url());
  if (url.origin !== origin) { await route.abort(); return; }
  try {
    const filename = path.join(assets, decodeURIComponent(url.pathname));
    const body = await readFile(filename);
    const types = { '.js': 'application/javascript', '.css': 'text/css', '.html': 'text/html', '.json': 'application/json', '.png': 'image/png', '.svg': 'image/svg+xml' };
    await route.fulfill({ body, contentType: types[path.extname(filename)] || 'application/octet-stream' });
  } catch { await route.fulfill({ status: 404, body: 'Not found' }); }
});
await context.exposeBinding('nativePost', async ({ page }, text) => {
  const request = JSON.parse(text), { op, args, id } = request;
  const tabId = [...pages].find(([, p]) => p === page)?.[0] ?? -1;
  let value = null, error = null;
  try {
    if (op === 'log') nativeErrors.push(args.message);
    else if (op === 'message.send') {
      const token = String(++key); messages.set(token, { page, id });
      const targets = args.tabId !== undefined ? [pages.get(args.tabId)] : [...pages.values()];
      const engine = tabId === 0 && !!args.chatEngine;
      const senderUrl = engine ? origin + '/modules/chatroom/chat.html?background=1' : page.url();
      for (const target of targets) await deliver(target, { type: 'message', key: token, exclude: args.contextId, message: args.message, sender: { id: 'bjtu-android', url: senderUrl, frameId: engine ? 1 : 0, tab: { id: tabId, url: page.url() } } });
      return;
    } else if (op === 'message.reply') {
      const finish = async () => { const p = messages.get(args.key); if (p && (args.handled || !p.claimed)) { messages.delete(args.key); await deliver(p.page, { type: 'result', id: p.id, value: args.value }); } };
      if (args.handled) await finish(); else setTimeout(() => { void finish(); }, 500);
    } else if (op === 'message.claim') { const p = messages.get(args.key); if (p) p.claimed = true;
    } else if (op.startsWith('storage.')) {
      const data = storage[args.area]; const changes = {};
      if (op === 'storage.set') for (const [k, v] of Object.entries(args.values)) { changes[k] = { oldValue: data[k], newValue: v }; data[k] = v; }
      else for (const k of op === 'storage.clear' ? Object.keys(data) : args.keys) { changes[k] = { oldValue: data[k] }; delete data[k]; }
      await broadcast('storage.onChanged', [changes, args.area]);
    } else if (op === 'http.send') {
      requests.push(args);
      if (args.url.includes('/fixture-network-error')) throw new Error('模拟断网：连接失败');
      let body = args.url.includes('getUserInfo') ? '{"STATUS":"1","result":null}' : '{}';
      let finalUrl = args.url;
      if (fixtureMode) {
        if (args.url.includes('getUserInfo')) body = JSON.stringify({ STATUS: '0', result: { loginName: 'android-test', userName: '测试用户', roleName: '学生', userId: 'test-user' } });
        else if (args.url.includes('queryCurrentXq')) body = JSON.stringify({ result: [{ xqCode: '2026-1', xqName: '测试学期', currentFlag: 2 }] });
        else if (args.url.includes('getCourseList')) body = JSON.stringify({ STATUS: '0', courseList: [{ id: 'test-course', course_name: '模拟课程' }] });
        else if (args.url.includes('getHomeWorkList')) body = JSON.stringify({ STATUS: '0', total: 1, courseNoteList: [{ id: 'test-work', title: '模拟作业', is_repeat: 1 }] });
        else if (args.url.includes('courseWorkInfo.shtml')) body = JSON.stringify({ STATUS: '0' });
        else if (args.url.includes('/ve/s.shtml')) body = '<!--  史家跳转首页 --><script>location.href="http://123.121.147.7:88/ve/back/core/main/index.shtml?method=index&type=qxkt";</script>';
        else if (args.url.includes('/ve/back/core/main/index.shtml') || args.url.includes('method=toCoursePlatformIndex')) {
          finalUrl = 'http://123.121.147.7:88/ve/back/coursePlatform/coursePlatform.shtml?method=toCoursePlatformIndex&sessionId=fixture-navigation';
          body = '<script>function getCourseList(){xhr.setRequestHeader("sessionId","fixture-course-api");}</script>';
        }
        else if (args.url.includes('/sso/login') && args.method === 'POST') { body = '<html>登录完成</html>'; finalUrl = 'https://uc.bjtu.edu.cn/user/login'; }
        else if (args.url.includes('/sso/login')) body = '<form id="loginForm"><input name="flowId" value="fixture-flow"></form><script>var ssoConfig={"sm2":{"enabled":true,"publicKey":"BODRvanw6zRADsauiMXUDHi7b3uBEyYNcNR1ShaKpB+kfKDcwlYc+kxczAYUCVWganZotiPY8ruRo31R3p3t4og="}};var error=null;</script>';
        else if (args.url.includes('/api/uc/userinfo')) body = JSON.stringify({ code: 0, data: { username: 'android-test', name: '测试用户' } });
      }
      if (args.url.includes('/fixture-large-response')) body = 'x'.repeat(220000);
      const responseId = `response-${++key}`;
      replyBodies.set(responseId, args.url.includes('/ve/s.shtml') ? gbkBuffer(body) : Buffer.from(body));
      value = { status: args.url.includes('/fixture-no-content') ? 204 : 200, url: finalUrl, headers: { 'content-type': 'application/json' }, responseId };
    } else if (op === 'http.response.read') {
      const buffer = replyBodies.get(args.responseId); if (!buffer) throw new Error('响应已释放');
      const end = Math.min(args.offset + 65536, buffer.length);
      value = { data: buffer.subarray(args.offset, end).toString('base64'), done: end === buffer.length };
      if (value.done) replyBodies.delete(args.responseId);
    } else if (op === 'http.response.close') replyBodies.delete(args.responseId);
    else if (op === 'clipboard.read') value = clipboardEntries;
    else if (op === 'clipboard.set') clipboardText = args.text;
    else if (op === 'clipboard.get') value = clipboardText;
    else if (op === 'http.begin') bodies.set(args.requestId, []);
    else if (op === 'http.body') bodies.get(args.requestId)?.push(Buffer.from(args.data, 'base64'));
    else if (op === 'file.save') {
      value = {filename:args.filename, mime:args.mime, content:Buffer.concat(bodies.get(args.requestId)).toString()};
      bodies.delete(args.requestId);
    }
    else if (op === 'cookies.getAll' || op === 'tabs.query' || op === 'scripts.list') value = [];
    else if (op === 'alarm.create') alarms.set(args.name, args);
    else if (op === 'alarm.get') value = alarms.get(args.name) || null;
    else if (op === 'alarm.list') value = [...alarms.values()];
    else if (op === 'notification.list') value = {};
    else if (op === 'rules.update') { for (const id of args.removeRuleIds || []) rules.delete(id); for (const rule of args.addRules || []) rules.set(rule.id, rule); }
    else if (op === 'rules.list') value = [...rules.values()];
    else if (op === 'runtime.contexts') value = [...pages].map(([tabId, p]) => ({ contextType: tabId === 0 ? 'BACKGROUND' : 'TAB', documentUrl: p.url(), tabId }));
    else if (op === 'tabs.get') value = { id: args.id, windowId: args.id, url: pages.get(args.id)?.url(), active: true };
    else if (op === 'tabs.create') value = { id: 99, url: args.url };
    else if (op === 'background.ready') globalThis.backgroundReady = true;
    else if (op === 'app.ready') globalThis.appReady = true;
    else if (!['http.begin', 'http.body', 'http.cancel', 'http.dispose', 'cookies.get', 'cookies.set', 'cookies.remove', 'scripts.register', 'scripts.remove', 'action.set', 'alarm.clear', 'port.connect', 'port.message', 'port.disconnect', 'clipboard.set'].includes(op)) throw new Error('测试宿主缺少接口：' + op);
  } catch (e) { error = e.message; }
  await deliver(page, { type: 'result', id, value, error });
});
async function open(id, relative) {
  const page = await context.newPage(); pages.set(id, page);
  page.on('pageerror', error => pageErrors.push(error.stack));
  await page.addInitScript(boot => { window.__androidBoot = boot; window.BjtuHost = { postMessage: text => { void window.nativePost(text); } }; }, { id, storage: storage.local, session: {}, sync: {}, manifest, system: nativeSystem });
  await page.goto(origin + '/' + relative); return page;
}
try {
  const background = await open(0, 'android/background.html');
  await background.waitForFunction(() => globalThis.AndroidRuntime && typeof globalThis.BjtuVeLoginService === 'object', null, { timeout: 15000 }).catch(() => {});
  const page = await open(1, 'app/app.html');
  await page.waitForFunction(() => document.documentElement.dataset.modulesReady === '1', null, { timeout: 20000 });
  await page.waitForTimeout(2000);
  const available = await page.evaluate(() => __bjtuAvailableModules);
  for (const module of ['ve', 'sso', 'academic', 'mail', 'captcha', 'chatroom']) assert.equal(available[module], true, `${module} should be available`);
  for (const module of ['MJ', 'api', 'llm', 'local-bridge', 'updater', 'ykt']) assert.equal(available[module], false);
  const headerPlacement = await page.evaluate(() => {
    const header = document.querySelector('.top-inline-controls'), version = document.querySelector('#version-info');
    const previous = version.getAttribute('style'); version.style.cssText = 'display:block;width:260px;flex-shrink:0';
    const h = header.getBoundingClientRect(), b = document.querySelector('#open-options-btn').getBoundingClientRect();
    if (previous == null) version.removeAttribute('style'); else version.setAttribute('style', previous);
    return { top: Math.abs(b.top - h.top), right: Math.abs(b.right - h.right) };
  });
  assert.ok(headerPlacement.top < 2 && headerPlacement.right < 2, JSON.stringify(headerPlacement));
  assert.equal(await page.locator('.course-header').evaluate(node => getComputedStyle(node).display), 'none');
  const network = await page.evaluate(async () => {
    const failures = await Promise.all(Array.from({ length: 12 }, () => fetch('https://sso.bjtu.edu.cn/fixture-network-error').then(() => false, error => error.message.includes('模拟断网'))));
    const text = await (await fetch('https://sso.bjtu.edu.cn/fixture-large-response')).text();
    const empty = await (await fetch('https://sso.bjtu.edu.cn/fixture-no-content')).text();
    const controller = new AbortController();
    const aborted = await fetch('https://sso.bjtu.edu.cn/fixture-large-response', { signal: controller.signal });
    controller.abort();
    const canceled = await aborted.text().then(() => false, () => true);
    return { failures, length: text.length, empty, canceled };
  });
  assert.ok(network.failures.every(Boolean)); assert.equal(network.length, 220000); assert.equal(network.empty, ''); assert.equal(network.canceled, true);
  clipboardEntries = [{ types: ['text/plain'], data: { 'text/plain': Buffer.from('剪贴板测试').toString('base64') } },
    { types: ['image/png'], data: { 'image/png': (await readFile(path.join(assets, 'icons/16.png'))).toString('base64') } }];
  const pasted = await page.evaluate(async () => {
    await navigator.clipboard.writeText('文本往返');
    const text = await navigator.clipboard.readText();
    const result = await BjtuVeUploadCommon.readClipboardFiles();
    return { text, count: result.files.length, types: result.files.map(file => file.type), first: await result.files[0].text() };
  });
  assert.equal(pasted.text, '文本往返'); assert.equal(pasted.count, 2); assert.deepEqual(pasted.types.map(type => type.split(';')[0]), ['text/plain', 'image/png']); assert.equal(pasted.first, '剪贴板测试');
  await page.evaluate(() => chrome.storage.local.set({ themeMode: 'system', animationMode: 'system', animationSpeed: 1.5 }));
  nativeSystem = { dark: true, animationScale: 2 }; await broadcast('system.changed', [nativeSystem]);
  await page.waitForFunction(() => document.documentElement.dataset.colorScheme === 'dark' && BjtuMotion.getSpeed() === 0.5);
  const darkBackground = await page.evaluate(() => getComputedStyle(document.body).backgroundColor);
  const options = await open(2, 'options/options.html');
  await options.locator('#chatroomBackgroundEnabled').waitFor({state:'attached',timeout:20000});
  assert.equal(await options.locator('#chatroomBackgroundEnabled').isEnabled(), true);
  await options.waitForFunction(() => document.querySelector('#animationSpeedValue')?.disabled && document.querySelector('#animationSpeedValue')?.value === '0.5');
  await page.evaluate(() => chrome.storage.local.set({ animationMode: 'on', themeMode: 'light' }));
  await page.waitForFunction(() => document.documentElement.dataset.colorScheme === 'light' && BjtuMotion.getSpeed() === 1.5);
  assert.notEqual(await page.evaluate(() => getComputedStyle(document.body).backgroundColor), darkBackground, 'theme must change painted body colors, not only DOM attributes');
  nativeSystem = { dark: true, animationScale: 0 }; await broadcast('system.changed', [nativeSystem]);
  await page.evaluate(() => chrome.storage.local.set({ animationMode: 'system', themeMode: 'system' }));
  await page.waitForFunction(() => !BjtuMotion.isEnabled() && document.documentElement.dataset.colorScheme === 'dark');
  nativeSystem = { dark: false, animationScale: 0.5 }; await broadcast('system.changed', [nativeSystem]);
  await page.waitForFunction(() => BjtuMotion.isEnabled() && BjtuMotion.getSpeed() === 2 && document.documentElement.dataset.colorScheme === 'light');
  nativeSystem = { dark: false, animationScale: 1 }; await broadcast('system.changed', [nativeSystem]);
  await options.close(); pages.delete(2);
  const state = await page.evaluate(async () => {
    await chrome.storage.local.set({ bridgeTest: { value: 42 } });
    await chrome.storage.sync.remove('bridgeTest');
    return chrome.storage.local.get('bridgeTest');
  });
  assert.deepEqual(state, { bridgeTest: { value: 42 } });
  assert.equal(await background.evaluate(async () => (await chrome.storage.local.get('bridgeTest')).bridgeTest.value), 42);
  const callbackResult = await page.evaluate(() => new Promise(resolve => chrome.storage.local.get('bridgeTest', resolve)));
  assert.deepEqual(callbackResult, state);
  assert.ok(globalThis.backgroundReady, 'background initialization reached the ready marker');
  await background.evaluate(() => chrome.runtime.onMessage.addListener((message, sender, respond) => {
    if (message?.type === 'ANDROID_DELAYED_FIXTURE') { setTimeout(() => respond({ ok: true }), 800); return true; }
  }));
  assert.deepEqual(await page.evaluate(() => chrome.runtime.sendMessage({ type: 'ANDROID_DELAYED_FIXTURE' })), { ok: true }, 'async replies must not be preempted by unrelated contexts');
  const offscreenPing = await background.evaluate(async () => {
    await chrome.offscreen.closeDocument();
    await chrome.offscreen.createDocument({ url: 'modules/captcha/offscreen.html' });
    const response = await chrome.runtime.sendMessage({ type: 'VE_CAPTCHA_OFFSCREEN_PING' });
    await chrome.offscreen.closeDocument(); return response;
  });
  assert.equal(offscreenPing.ready, true, 'captcha iframe must receive messages from its own background host');
  const captchaOptions = await open(3, 'modules/captcha/options.html');
  for (const mode of ['light', 'dark']) {
    await captchaOptions.evaluate(mode => document.documentElement.dataset.colorScheme = mode, mode);
    const labels = await captchaOptions.evaluate(() => ['#captcha-model-label > span','.cas-captcha-toggle-label'].map(selector => {
      const style = getComputedStyle(document.querySelector(selector)); return [style.color,style.fontSize,style.fontWeight];
    }));
    assert.deepEqual(labels[0], labels[1], `captcha toggle styles differ in ${mode}`);
  }
  pages.delete(3); await captchaOptions.close();
  fixtureMode = true;
  const login = await page.evaluate(() => chrome.runtime.sendMessage({ type: 'VE_LOGIN_WITH_PASSWORD', payload: { loginName: 'android-test', password: '0123456789abcdef', passcode: '1234', recordHistory: false } }));
  assert.equal(login.ok, true, JSON.stringify(login));
  const courseFlow = await page.evaluate(async () => {
    await __bjtuVeAppReady;
    const core = BjtuVeHomeworkCore;
    const user = await core.fetchCurrentUserInfo();
    const terms = await core.fetchTerms();
    const courses = await core.fetchCourses(terms[0].xqCode);
    const homeworks = await core.fetchCourseHomework(courses[0].id);
    const submission = await core.submitHomework(courses[0].id, homeworks[0], '模拟提交，未连接真实平台', [], { confirmedNonRepeat: true });
    return { user, terms, courses, homeworks, submission };
  });
  assert.equal(courseFlow.user.loginName, 'android-test'); assert.equal(courseFlow.courses.length, 1); assert.equal(courseFlow.homeworks.length, 1); assert.equal(courseFlow.submission.submitted, true);
  const sso = await page.evaluate(() => chrome.runtime.sendMessage({ type: 'SSO_LOGIN_WITH_PASSWORD', payload: { loginName: 'android-test', password: 'fixture-password' } }));
  assert.equal(sso.ok, true, JSON.stringify(sso));
  const upload = await page.evaluate(() => new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest(); xhr.open('POST', 'http://123.121.147.7:88/fixture-upload');
    xhr.onload = () => resolve(xhr.status); xhr.onerror = reject;
    const form = new FormData(); form.append('file', new File(['test upload'], 'fixture.txt')); xhr.send(form);
  }));
  assert.equal(upload, 200);
  assert.ok([...bodies.values()].some(parts => Buffer.concat(parts).toString().includes('test upload')), 'multipart upload reached the host without losing the file');
  fixtureMode = false;
  const screenshotDir = path.join(root, 'build/verification'); await mkdir(screenshotDir, { recursive: true });
  await page.waitForFunction(() => !document.documentElement.classList.contains('app-options-loading'));
  // The extension now prompts for login after the mock server reports an expired session.
  const loginPromptClose = page.locator('#__bjtu_portal_login_host__ #__bjtu_portal_close__');
  if (await loginPromptClose.count()) await loginPromptClose.click();
  await page.evaluate(() => {
    const fixture = document.createElement('div'); fixture.style.height = '3000px';
    fixture.textContent = '触摸滚动测试（模拟课程列表）';
    document.querySelector('#course-list').replaceChildren(fixture);
  });
  const stage = page.locator('.course-list-stage');
  const before = await stage.boundingBox();
  const left = await page.locator('.left-column').boundingBox();
  assert.ok(before.y >= left.y + left.height, 'course helper must be below the resources pane');
  const cdp = await context.newCDPSession(page);
  async function swipe(x, from, to) {
    await cdp.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [{ x, y: from }] });
    for (let i = 1; i <= 12; i++) {
      await cdp.send('Input.dispatchTouchEvent', { type: 'touchMove', touchPoints: [{ x, y: from + (to - from) * i / 12 }] });
      await page.waitForTimeout(20);
    }
    await cdp.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
    await page.waitForTimeout(200);
  }
  await swipe(before.x + before.width / 2, before.y + before.height - 35, before.y + 25);
  assert.ok(await stage.evaluate(node => node.scrollTop) > 40, 'a real touch swipe must scroll the course list');
  const divider = await page.locator('.column-resizer').boundingBox();
  await swipe(divider.x + 20, divider.y + 5, divider.y - 80);
  const resized = await stage.boundingBox();
  assert.ok(resized.height > before.height + 40, `divider must resize course pane: ${JSON.stringify({ before, resized })}`);
  await page.locator('.column-collapse-toggle').click();
  await page.waitForTimeout(250);
  assert.ok(await page.evaluate(() => document.body.classList.contains('course-helper-focus')), 'toggle expands helper');
  assert.ok((await stage.boundingBox()).height > resized.height + 50, 'full screen increases available course height');
  await page.screenshot({ path: path.join(screenshotDir, 'portrait-course-fullscreen.png') });
  await page.locator('.column-collapse-toggle').click();
  await page.waitForTimeout(250);
  assert.ok(Math.abs((await stage.boundingBox()).height - resized.height) < 5, 'restore keeps the dragged split ratio');
  await page.screenshot({ path: path.join(screenshotDir, 'portrait-workbench.png') });
  await page.evaluate(() => document.getElementById('mail-fullscreen-button').click());
  await page.waitForSelector('.fullscreen-module-portrait-group [data-module="mail"]:not([hidden])', { timeout: 15000 });
  await page.waitForSelector('.fullscreen-module-portrait-group [data-module="sso"]', { state: 'attached', timeout: 15000 });
  await page.waitForFunction(() => {
    const group = document.querySelector('.fullscreen-module-portrait-group');
    const mail = group?.querySelector('[data-module="mail"]');
    const sso = group?.querySelector('[data-module="sso"]');
    return !!mail && !!sso && !mail.inert && sso.inert && group.getAnimations().length === 0;
  });
  assert.equal(await page.locator('#android-panel-stack').count(), 0, 'Android must not reparent extension windows');
  const rects = await page.locator('.fullscreen-module-portrait-group > section:not([hidden]):not([inert])').evaluateAll(nodes => nodes.map(n => ({ module: n.dataset.module, top: n.getBoundingClientRect().top, bottom: n.getBoundingClientRect().bottom, width: n.getBoundingClientRect().width })));
  assert.deepEqual(rects.map(rect => rect.module), ['mail']);
  const mailPickerOptions = await page.locator('.fullscreen-module-portrait-group [data-module="mail"] .portrait-module-picker option').evaluateAll(nodes => nodes.map(node => node.value));
  assert.ok(mailPickerOptions.includes('mail') && mailPickerOptions.includes('sso'), JSON.stringify(mailPickerOptions));
  await page.screenshot({ path: path.join(screenshotDir, 'portrait-panels.png') });
  await page.evaluate(() => document.getElementById('academic-fullscreen-button').click());
  await page.waitForSelector('.fullscreen-module-portrait-group [data-module="academic"]:not([hidden])', { timeout: 15000 });
  await page.waitForFunction(() => {
    const group = document.querySelector('.fullscreen-module-portrait-group');
    const academic = group?.querySelector('[data-module="academic"]');
    return !!academic && !academic.inert && group.getAnimations().length === 0;
  });
  const academicRects = await page.locator('.fullscreen-module-portrait-group > section:not([hidden]):not([inert])').evaluateAll(nodes => nodes.map(n => ({ module: n.dataset.module, top: n.getBoundingClientRect().top, bottom: n.getBoundingClientRect().bottom })));
  assert.deepEqual(academicRects.map(rect => rect.module), ['academic']);
  const academicPickerOptions = await page.locator('.fullscreen-module-portrait-group [data-module="academic"] .portrait-module-picker option').evaluateAll(nodes => nodes.map(node => node.value));
  assert.ok(academicPickerOptions.includes('academic') && academicPickerOptions.includes('mail') && academicPickerOptions.includes('sso'), JSON.stringify(academicPickerOptions));
  const portraitWindowCount = await page.locator('.fullscreen-module-portrait-group > section').count();
  assert.ok(portraitWindowCount >= 3, String(portraitWindowCount));
  await page.screenshot({ path: path.join(screenshotDir, 'portrait-academic.png') });
  for (const className of ['mail-message-preview-card', 'academic-course-hover-card']) {
    const above = await page.evaluate(className => {
      const card = document.createElement('div'); card.className = className; card.textContent = '浮窗层级测试';
      card.style.cssText = 'top:200px;left:20px;width:300px;height:150px;pointer-events:auto'; document.body.append(card);
      const above = card.contains(document.elementFromPoint(80, 230)); card.remove(); return above;
    }, className);
    assert.ok(above, `${className} must paint above the module windows`);
  }
  await page.setViewportSize({ width: 844, height: 390 });
  await page.waitForFunction(() => !document.querySelector('.fullscreen-module-portrait-group'));
  assert.equal(await page.locator('body > .fullscreen-module-window:not([hidden])').count(), portraitWindowCount, 'landscape uses the extension floating windows');
  await page.setViewportSize({ width: 390, height: 844 });
  await page.waitForSelector('.fullscreen-module-portrait-group [data-module="academic"]');
  assert.equal(await page.evaluate(() => AndroidRuntime.handleBack()), true, 'Back closes academic window');
  assert.equal(await page.evaluate(() => AndroidRuntime.handleBack()), true, 'Back is consumed during closing animation');
  await page.waitForFunction(() => !document.querySelector('.fullscreen-module-portrait-group'));
  assert.equal(await page.locator('.fullscreen-module-window[data-module="mail"]').evaluate(node => node.hidden), true, 'closing the grouped window closes mail too');
  assert.equal(await page.evaluate(() => AndroidRuntime.handleBack()), false, 'Back returns to native navigation when no floating window remains');
  await page.evaluate(() => document.getElementById('mail-fullscreen-button').click());
  await page.waitForSelector('.fullscreen-module-portrait-group [data-module="mail"]:not([hidden])');
  await page.evaluate(() => document.getElementById('chatroom-fullscreen-button').click());
  const chat = page.frameLocator('#chatroom-module-window iframe');
  await chat.locator('body.android-chatroom').waitFor({timeout:20000});
  await chat.locator('#sidebar-host .conversation-link').first().click({timeout:20000});
  await chat.locator('#message').waitFor({timeout:20000});
  assert.equal(await chat.locator('#share-screen').isVisible(), false, 'Android does not advertise screen capture');
  assert.equal(await chat.locator('#message').isVisible(), true, 'chat composer is accessible');
  await page.waitForFunction(() => {
    const r = document.getElementById('chatroom-module-window').getBoundingClientRect();
    return Math.abs(r.left) < 1 && Math.abs(r.top) < 1 && Math.abs(r.right - innerWidth) < 1 && Math.abs(r.bottom - innerHeight) < 1;
  });
  const savedBlob = await chat.locator('body').evaluate(async () => {
    const url = URL.createObjectURL(new Blob(['chat fixture'], {type:'application/pdf'}));
    try { return await AndroidRuntime.saveBlob(url, 'chat.pdf'); }
    finally { URL.revokeObjectURL(url); }
  });
  assert.deepEqual(savedBlob, {filename:'chat.pdf', mime:'application/pdf', content:'chat fixture'});
  const engineState = await chat.locator('body').evaluate(async () => {
    const engine = globalThis.BjtuChatroomTransport;
    if (typeof engine?.state !== 'function') throw new Error('Chatroom transport bridge is unavailable');
    const state = await engine.state();
    return { hasSelf: typeof state?.self?.id === 'string', background: state?.self?.background, foreground: state?.self?.foreground };
  });
  assert.equal(engineState.hasSelf, true, JSON.stringify(engineState));
  await page.evaluate(() => {
    const url = URL.createObjectURL(new Blob(['preview fixture'], {type:'text/plain'}));
    AndroidRuntime.previewBlob(url, 'fixture.txt', 'text/plain');
  });
  await page.locator('.android-file-preview[open] iframe[sandbox=""]').waitFor();
  assert.equal(await page.evaluate(() => AndroidRuntime.handleBack()), true, 'Back closes file preview first');
  await page.locator('.android-file-preview').waitFor({state:'detached'});
  assert.equal(await page.evaluate(() => AndroidRuntime.handleBack()), true, 'Back closes chatroom first');
  await page.waitForFunction(() => document.getElementById('chatroom-module-window').hidden);
  console.log(JSON.stringify({ available, pageErrors, nativeErrors, remoteRequests: requests.map(r => r.url), rects }, null, 2));
  assert.deepEqual(pageErrors, [], 'The copied foreground/background must start without JavaScript exceptions');
  assert.deepEqual(nativeErrors, [], 'Expected network failures must be handled without unhandled rejection logs');
} catch (error) {
  const directory = path.join(root, 'build/verification'); await mkdir(directory, { recursive: true });
  const page = pages.get(1);
  if (page && !page.isClosed()) await page.screenshot({ path: path.join(directory, 'failure.png') }).catch(() => {});
  throw error;
} finally { await browser.close(); }
