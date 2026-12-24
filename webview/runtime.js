(function installAndroidRuntime() {
  'use strict';
  if (globalThis.AndroidRuntime || location.origin !== 'https://bjtu-app.local') return;
  if (!globalThis.BjtuHost) throw new Error('Android 原生宿主未连接');
  const boot = globalThis.__androidBoot;
  if (!boot) throw new Error('Android 启动配置缺失');
  const pending = new Map(), events = new Map(), ports = new Map();
  let sequence = 0, lastError = null;
  const contextId = Math.random().toString(36).slice(2);
  const progressListeners = new Map();
  const base = 'https://bjtu-app.local/';
  let system = boot.system || null;
  const nativeMatchMedia = globalThis.matchMedia.bind(globalThis), systemQueries = new Map();
  class SystemMediaQuery extends EventTarget {
    constructor(query, key) {
      super(); this.media = query; this.key = key; this.original = nativeMatchMedia(query); this.previous = this.matches;
      this.original.addEventListener?.('change', () => this.update());
    }
    get matches() { return system ? this.key === 'dark' ? !!system.dark : system.animationScale === 0 : this.original.matches; }
    addListener(listener) { this.addEventListener('change', listener); }
    removeListener(listener) { this.removeEventListener('change', listener); }
    update() {
      if (this.previous === this.matches) return;
      this.previous = this.matches;
      const event = new Event('change'); Object.defineProperties(event, { matches: { value: this.matches }, media: { value: this.media } });
      this.dispatchEvent(event); this.onchange?.(event);
    }
  }
  globalThis.matchMedia = query => {
    const key = query === '(prefers-color-scheme: dark)' ? 'dark' : query === '(prefers-reduced-motion: reduce)' ? 'motion' : null;
    if (!key) return nativeMatchMedia(query);
    if (!systemQueries.has(query)) systemQueries.set(query, new SystemMediaQuery(query, key));
    return systemQueries.get(query);
  };
  globalThis.BJTU_ANDROID_WEBVIEW = true;
  globalThis.BJTU_ANDROID_BACKGROUND = location.pathname === '/android/background.html';
  const call = (op, args = {}) => new Promise((resolve, reject) => {
    const id = `${contextId}-${++sequence}`;
    const timer = setTimeout(() => { pending.delete(id); reject(new Error(`Android 操作超时：${op}`)); }, op === 'file.save' ? 900000 : op === 'http.send' ? 180000 : 90000);
    pending.set(id, { resolve, reject, timer });
    try { BjtuHost.postMessage(JSON.stringify({ id, op, args })); }
    catch (error) { clearTimeout(timer); pending.delete(id); reject(error); }
  });
  function event(name) {
    if (!events.has(name)) events.set(name, new Set());
    const handlers = events.get(name);
    return { addListener(fn, filter) { handlers.add({ fn, filter }); }, removeListener(fn) { for (const h of handlers) if (h.fn === fn) handlers.delete(h); }, hasListener(fn) { return [...handlers].some(h => h.fn === fn); } };
  }
  const matches = (url, pattern) => pattern === '<all_urls>' || new RegExp('^' + pattern.split('*').map(p => p.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).join('.*') + '$').test(url);
  function emit(name, ...args) {
    for (const { fn, filter } of events.get(name) || []) {
      if (filter?.urls && !filter.urls.some(p => matches(args[0]?.url || '', p))) continue;
      try { fn(...args); } catch (error) { console.error(name, error); }
    }
  }
  function dual(fn) {
    return (...args) => {
      const callback = typeof args.at(-1) === 'function' ? args.pop() : null;
      const result = Promise.resolve().then(() => fn(...args));
      if (!callback) return result;
      result.then(value => callback(value), error => {
        lastError = { message: error.message };
        try { callback(); } finally { lastError = null; }
      });
    };
  }
  function makePort(id, name, sender) {
    const port = { name, sender, onMessage: event(`port.${id}.message`), onDisconnect: event(`port.${id}.disconnect`),
      postMessage: message => { void call('port.message', { portId: id, message }); },
      disconnect: () => { void call('port.disconnect', { portId: id }); ports.delete(id); } };
    ports.set(id, port); return port;
  }
  async function receive(packet) {
    if (packet.type === 'result') {
      const p = pending.get(packet.id); if (!p) return;
      clearTimeout(p.timer); pending.delete(packet.id);
      packet.error ? p.reject(new Error(packet.error)) : p.resolve(packet.value); return;
    }
    if (packet.type === 'event') {
      if (packet.name === 'system.changed') {
        system = packet.args[0]; AndroidRuntime.system = system;
        for (const query of systemQueries.values()) query.update();
        dispatchEvent(new CustomEvent('android-system-change', { detail: system }));
      }
      if (packet.name === 'storage.onChanged') for (const [key, change] of Object.entries(packet.args[0])) {
        if ('newValue' in change) storage[packet.args[1]][key] = change.newValue;
        else delete storage[packet.args[1]][key];
      }
      if (packet.name === 'http.uploadProgress') progressListeners.get(packet.args[0].requestId)?.(packet.args[0]);
      emit(packet.name, ...packet.args); return;
    }
    if (packet.type === 'port.connect') { emit('runtime.onConnect', makePort(packet.portId, packet.name, packet.sender)); return; }
    if (packet.type === 'message') {
      if (packet.exclude === contextId) return;
      let replied = false, waiting = false;
      const respond = (value, handled = true) => { if (!replied) { replied = true; void call('message.reply', { key: packet.key, value: value ?? null, handled }); } };
      for (const { fn } of events.get('runtime.onMessage') || []) {
        try {
          const result = fn(packet.message, packet.sender, respond);
          if (result === true) waiting = true;
          else if (result?.then) { waiting = true; result.then(respond, error => respond({ ok: false, message: error.message })); }
        } catch (error) { console.error(error); respond({ ok: false, message: error.message }); }
      }
      if (waiting && !replied) void call('message.claim', { key: packet.key });
      if (!waiting && !replied) respond(null, false);
    }
  }
  const storage = { local: boot.storage || {}, session: boot.session || {}, sync: boot.sync || {} };
  const storageArea = area => ({
    get: dual(keys => {
      const data = storage[area];
      if (keys == null) return structuredClone(data);
      if (typeof keys === 'string') keys = [keys];
      if (Array.isArray(keys)) return Object.fromEntries(keys.filter(k => k in data).map(k => [k, structuredClone(data[k])]));
      return { ...keys, ...Object.fromEntries(Object.keys(keys).filter(k => k in data).map(k => [k, structuredClone(data[k])])) };
    }),
    set: dual(values => call('storage.set', { area, values })),
    remove: dual(keys => call('storage.remove', { area, keys: Array.isArray(keys) ? keys : [keys] })),
    clear: dual(() => call('storage.clear', { area }))
  });
  const runtime = {
    id: 'bjtu-android', get lastError() { return lastError; },
    getURL: (p = '') => new URL(String(p).replace(/^\/+/, ''), base).href,
    getManifest: () => boot.manifest,
    onMessage: event('runtime.onMessage'), onConnect: event('runtime.onConnect'), onInstalled: event('runtime.onInstalled'), onStartup: event('runtime.onStartup'),
    sendMessage: dual(message => call('message.send', { message, contextId,
      chatEngine: boot.id === 0 && window !== top && location.href === base + 'modules/chatroom/chat.html?background=1' })),
    openOptionsPage: dual(() => call('tabs.create', { url: base + 'options/options.html' })),
    getContexts: dual(async (filter = {}) => {
      const contexts = await call('runtime.contexts');
      if (frame) contexts.push({contextType:'OFFSCREEN_DOCUMENT',documentUrl:frame.src,frameId:0});
      return contexts.filter(context => (!filter.contextTypes || filter.contextTypes.includes(context.contextType))
        && (!filter.documentUrls || filter.documentUrls.includes(context.documentUrl)));
    }),
    connect: (options = {}) => {
      const id = `${boot.id}-${++sequence}`;
      const port = makePort(id, options.name || '');
      void call('port.connect', { portId: id, name: options.name || '' }); return port;
    },
    reload: () => location.reload(), setUninstallURL: dual(() => undefined)
  };
  const tabs = {
    create: dual(options => call('tabs.create', options)),
    query: dual(options => call('tabs.query', options)), get: dual(id => call('tabs.get', { id })),
    getCurrent: dual(() => call('tabs.get', { id: boot.id })),
    update: dual((id, options) => typeof id === 'object' ? call('tabs.update', { id: boot.id, ...id }) : call('tabs.update', { id, ...options })),
    remove: dual(ids => call('tabs.remove', { ids: Array.isArray(ids) ? ids : [ids] })),
    reload: dual(id => call('tabs.reload', { id: id ?? boot.id })),
    sendMessage: dual((tabId, message) => call('message.send', { tabId, message, contextId })),
    onCreated: event('tabs.onCreated'), onUpdated: event('tabs.onUpdated'), onRemoved: event('tabs.onRemoved')
  };
  const windows = {
    create: dual(async options => { const tab = await tabs.create({ url: Array.isArray(options.url) ? options.url[0] : options.url, active: options.focused !== false }); return { id: tab.id, tabs: [tab] }; }),
    get: dual(id => call('tabs.get', { id }).then(tab => ({ id, tabs: [tab], state: 'normal' }))),
    getCurrent: dual(() => ({ id: boot.id, type: 'normal' })),
    update: dual((id, options) => tabs.update(id, { active: options?.focused !== false }).then(tab => ({ id, tabs: [tab] }))),
    remove: dual(id => tabs.remove(id)), onRemoved: event('windows.onRemoved')
  };
  const action = { onClicked: event('action.onClicked'), getUserSettings: dual(() => ({ isOnToolbar: true })) };
  for (const method of ['setPopup', 'setBadgeText', 'setBadgeBackgroundColor', 'setTitle', 'setIcon']) action[method] = dual(options => call('action.set', { method, options }));
  action.getPopup = dual(() => '');
  let frame;
  const offscreen = {
    hasDocument: dual(() => !!frame),
    createDocument: dual(async ({ url }) => {
      if (frame) return;
      frame = document.createElement('iframe'); frame.hidden = true;
      frame.src = runtime.getURL(url);
      await new Promise((resolve, reject) => { frame.onload = resolve; frame.onerror = reject; document.body.append(frame); });
    }), closeDocument: dual(() => { frame?.remove(); frame = null; })
  };
  const scripting = {
    executeScript: dual(async details => {
      let code = '';
      if (details.files) for (const file of details.files) code += await (await originalFetch(runtime.getURL(file))).text() + '\n';
      else if (details.func) code = `(${details.func.toString()})(...${JSON.stringify(details.args || [])})`;
      return call('script.execute', { ...details, func: undefined, code });
    }),
    registerContentScripts: dual(scripts => call('scripts.register', { scripts })),
    getRegisteredContentScripts: dual(() => call('scripts.list')),
    unregisterContentScripts: dual(options => call('scripts.remove', options))
  };
  const chrome = { runtime, tabs, windows, scripting, action, offscreen,
    storage: { local: storageArea('local'), session: storageArea('session'), sync: storageArea('sync'), onChanged: event('storage.onChanged') },
    cookies: { onChanged: event('cookies.onChanged') },
    webRequest: {},
    declarativeNetRequest: { updateSessionRules: dual(options => call('rules.update', options)), getSessionRules: dual(() => call('rules.list')) },
    alarms: { create: dual((name, info) => call('alarm.create', { name, ...info })), clear: dual(name => call('alarm.clear', { name })), get: dual(name => call('alarm.get', { name })), getAll: dual(() => call('alarm.list')), onAlarm: event('alarms.onAlarm') },
    notifications: { onClicked: event('notifications.onClicked'), onButtonClicked: event('notifications.onButtonClicked'), onClosed: event('notifications.onClosed'),
      create: dual((id, options) => call('notification.create', typeof id === 'object' ? { options: id } : { id, options })),
      clear: dual(id => call('notification.clear', { id })), update: dual((id, options) => call('notification.create', { id, options })), getAll: dual(() => call('notification.list')) },
    downloads: { download: dual(options => call('download.start', options)), search: dual(options => call('download.search', options)), cancel: dual(id => call('download.cancel', { id })), onChanged: event('downloads.onChanged') }
  };
  for (const method of ['get', 'getAll', 'set', 'remove']) chrome.cookies[method] = dual(options => call(`cookies.${method}`, options));
  for (const name of ['onBeforeRequest', 'onBeforeSendHeaders', 'onHeadersReceived', 'onCompleted', 'onErrorOccurred', 'onBeforeRedirect']) chrome.webRequest[name] = event(`webRequest.${name}`);
  globalThis.chrome = chrome;
  // Frame runtimes share the native host of their trusted, same-origin parent.
  globalThis.AndroidRuntime = { call, receive, emit, ready: Promise.resolve(boot), boot, system };
  globalThis.__androidReceive = packet => {
    void receive(packet);
    for (const child of document.querySelectorAll('iframe')) {
      try { if (child.contentWindow?.location.origin === base.slice(0, -1)) child.contentWindow.__androidReceive?.(packet); } catch {}
    }
  };
  const originalFetch = globalThis.fetch.bind(globalThis);
  function bytesToBase64(bytes) {
    let value = ''; for (let offset = 0; offset < bytes.length; offset += 8192) value += String.fromCharCode(...bytes.subarray(offset, offset + 8192));
    return btoa(value);
  }
  // Only the optional renderers and OCR core are writable, never the app itself.
  const componentDirectory = (path = '') => ({
    path,
    queryPermission: async ({mode}={}) => mode === 'read' ? 'granted' : 'denied',
    getDirectoryHandle: async name => componentDirectory(path ? path + '/' + name : name),
    async *values() {
      const size = await call('component.size', {path});
      yield {kind:'file', getFile:async () => ({size})};
    }
  });
  const root = async () => componentDirectory();
  async function writeFile(directory, path, input) {
    const bytes = input instanceof Uint8Array ? input : new Uint8Array(input);
    for (let offset=0; offset<bytes.length; offset+=65536) {
      const data = bytesToBase64(bytes.subarray(offset,offset+65536));
      await call('component.write',{path,offset,data,last:offset+65536>=bytes.length});
    }
  }
  globalThis.BjtuUpdateFileSystem = {
    readDirectoryHandle:root, writeFile,
    withInstallLock:fn=>navigator.locks.request('android-component-install',fn),
    removeEntry:(dir,name)=>call('component.remove',{path:dir.path+'/'+name})
  };
  globalThis.BjtuDirectoryPermission = {request:options=>options?.audit ? null : root()};
  globalThis.BjtuUpdaterModuleManager = {
    getWritableDirectory:root,
    removeManagedFile:(_,path)=>call('component.remove',{path}),
    captchaCoreExistsInDirectory:()=>BjtuCaptchaAssets.extensionCoreExists(),
    async prepareCaptchaAssets({onProgress,modelReady}) {
      const assets=globalThis.BjtuCaptchaAssets;
      if (!modelReady) await assets.ensureModel({onProgress});
      return navigator.locks.request('android-component-install',async()=>{
        if (!await assets.extensionCoreExists()) {
          const bytes=await assets.downloadCore({onProgress});
          onProgress?.({phase:'write',completed:0,total:1});
          await writeFile(null,assets.CORE_RELATIVE_PATH,bytes);
          onProgress?.({phase:'write',completed:1,total:1});
          if (!await assets.extensionCoreExists()) throw new Error('OCR 核心安装校验失败');
        }
        return {coreReady:true,modelReady:true,corePending:false,written:0};
      });
    }
  };
  globalThis.__bjtuUpdaterReady = Promise.resolve(true);
  globalThis.fetch = async (input, options) => {
    const request = new Request(input, options);
    if (new URL(request.url).origin === location.origin || !/^https?:/.test(request.url)) return originalFetch(request);
    const requestId = `${boot.id}-${contextId}-${Date.now()}-${++sequence}`;
    if (options?.androidUploadProgress) progressListeners.set(requestId, options.androidUploadProgress);
    let responseId = null, streaming = false;
    const release = () => {
      request.signal?.removeEventListener('abort', abort);
      if (responseId) void call('http.response.close', { responseId }).catch(() => {});
    };
    const abort = () => { void call('http.cancel', { requestId }).catch(() => {}); release(); };
    request.signal?.throwIfAborted();
    request.signal?.addEventListener('abort', abort, { once: true });
    try {
      await call('http.begin', { requestId });
      if (request.body) {
        const reader = request.body.getReader();
        while (true) { const { done, value } = await reader.read(); if (done) break;
          request.signal?.throwIfAborted();
          for (let i = 0; i < value.length; i += 65536) await call('http.body', { requestId, data: bytesToBase64(value.subarray(i, i + 65536)) });
        }
      }
      request.signal?.throwIfAborted();
      const reply = await call('http.send', { requestId, url: request.url, method: request.method,
        headers: Object.fromEntries(request.headers), credentials: request.credentials, redirect: request.redirect });
      responseId = reply.responseId;
      request.signal?.throwIfAborted();
      let body = Uint8Array.from(atob(reply.body || ''), ch => ch.charCodeAt(0));
      if (responseId) {
        let offset = 0;
        body = new ReadableStream({
          async pull(controller) {
            try {
              request.signal?.throwIfAborted();
              const chunk = await call('http.response.read', { responseId, offset });
              request.signal?.throwIfAborted();
              const bytes = Uint8Array.from(atob(chunk.data), ch => ch.charCodeAt(0)); offset += bytes.length;
              if (bytes.length) controller.enqueue(bytes);
              if (chunk.done) { controller.close(); release(); }
            } catch (error) { controller.error(error); release(); }
          },
          cancel() { release(); }
        });
        streaming = true;
      }
      const noBody = [101, 204, 205, 304].includes(reply.status) || request.method === 'HEAD';
      if (noBody) { if (body instanceof ReadableStream) await body.cancel(); streaming = false; }
      const response = new Response(noBody ? null : body, { status: reply.status, headers: reply.headers });
      Object.defineProperties(response, { url: { value: reply.url }, redirected: { value: reply.url !== request.url } });
      return response;
    } finally { if (!streaming) release(); progressListeners.delete(requestId); void call('http.dispose', { requestId }).catch(() => {}); }
  };
  // WebView can block IP-based HTTP images before shouldInterceptRequest.
  // Retry only failed VE images through the native transport and its cookie jar.
  document.addEventListener('error', async event => {
    const img = event.target;
    if (!(img instanceof HTMLImageElement)) return;
    const src = img.currentSrc || img.src;
    if (!src.startsWith('http://123.121.147.7:88/ve/')) return;
    try {
      const response = await fetch(src, {credentials:'include'});
      if (!response.ok) return;
      const blob = await response.blob();
      if (!blob.type.startsWith('image/') || !blob.size) return;
      const reader = new FileReader();
      reader.onload = () => {
        if (img.isConnected && img.src === src) img.src = reader.result;
      };
      reader.readAsDataURL(blob);
    } catch (error) { console.warn('VE 图片加载失败', error); }
  }, true);
  // XHR uploads use the same native transport and cookie jar as fetch/login.
  class NativeXHR extends EventTarget {
    constructor() { super(); this.upload = new EventTarget(); this.headers = {}; this.readyState = 0; this.status = 0; this.responseType = ''; this.responseText = ''; this.timeout = 0; }
    fire(name, target = this, detail = {}) { const event = new ProgressEvent(name, detail); target.dispatchEvent(event); target[`on${name}`]?.(event); }
    open(method, url, async = true) { if (!async) throw new Error('Android 不支持同步 XHR'); this.method = method; this.url = new URL(url, location.href).href; this.readyState = 1; }
    setRequestHeader(key, value) { this.headers[key] = value; }
    getResponseHeader(key) { return this.responseHeaders?.get(key); }
    getAllResponseHeaders() { return [...(this.responseHeaders || [])].map(([k, v]) => `${k}: ${v}`).join('\r\n'); }
    abort() { this.controller?.abort(); }
    async send(body) {
      this.controller = new AbortController();
      let timedOut = false;
      const timer = this.timeout ? setTimeout(() => { timedOut = true; this.abort(); }, this.timeout) : null;
      try {
        this.fire('loadstart'); this.fire('loadstart', this.upload);
        const response = await fetch(this.url, { method: this.method, headers: this.headers, body, signal: this.controller.signal, credentials: 'include',
          androidUploadProgress: progress => this.fire('progress', this.upload, { lengthComputable: true, loaded: progress.loaded, total: progress.total }) });
        this.status = response.status; this.responseURL = response.url; this.responseHeaders = response.headers;
        this.readyState = 2; this.fire('readystatechange');
        const buffer = await response.arrayBuffer();
        const type = response.headers.get('content-type') || '';
        if (this.responseType === 'arraybuffer') this.response = buffer;
        else if (this.responseType === 'blob') this.response = new Blob([buffer], { type });
        else {
          this.responseText = new TextDecoder(/(?:gbk|gb2312)/i.test(type) ? 'gbk' : 'utf-8').decode(buffer);
          this.response = this.responseType === 'json' ? JSON.parse(this.responseText) : this.responseText;
        }
        this.responseXML = /xml|html/.test(type) ? new DOMParser().parseFromString(this.responseText, 'text/html') : null;
        this.fire('load', this.upload); this.fire('loadend', this.upload);
        this.readyState = 4; this.fire('readystatechange'); this.fire('load');
      } catch (error) {
        this.readyState = 4; this.fire('readystatechange');
        this.fire(timedOut ? 'timeout' : this.controller.signal.aborted ? 'abort' : 'error');
      } finally { clearTimeout(timer); this.fire('loadend'); }
    }
  }
  globalThis.XMLHttpRequest = NativeXHR;
  const saveBlob = async (url, filename) => {
    const response = await originalFetch(url);
    const requestId = `save-${contextId}-${++sequence}`;
    await call('http.begin', { requestId });
    const reader = response.body.getReader();
    while (true) {
      const { value, done } = await reader.read(); if (done) break;
      for (let i = 0; i < value.length; i += 65536) await call('http.body', { requestId, data: bytesToBase64(value.subarray(i, i + 65536)) });
    }
    return call('file.save', { requestId, filename: filename || 'export', mime: response.headers.get('content-type') || 'application/octet-stream' });
  };
  AndroidRuntime.saveBlob = (url, filename) => saveBlob(url, filename).catch(error => alert(error.message));
  AndroidRuntime.previewBlob = (url, filename, type) => {
    const dialog = document.createElement('dialog');
    dialog.className = 'android-file-preview';
    const header = document.createElement('header');
    const title = document.createElement('span'); title.textContent = filename;
    const close = document.createElement('button'); close.textContent = '关闭'; close.onclick = () => dialog.close();
    header.append(title, close);
    const kind = type.split('/')[0];
    const media = document.createElement(({image:'img',audio:'audio',video:'video'})[kind] || 'iframe');
    if (media instanceof HTMLMediaElement) media.controls = true;
    if (media instanceof HTMLIFrameElement) media.setAttribute('sandbox', '');
    media.title = filename; media.src = url;
    dialog.append(header, media);
    dialog.addEventListener('close', () => { dialog.remove(); URL.revokeObjectURL(url); }, {once:true});
    document.body.append(dialog);
    dialog.showModal();
  };
  const anchorClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    if (this.hasAttribute('download')) {
      const result = /^(blob:|data:)/.test(this.href) ? saveBlob(this.href, this.download) : chrome.downloads.download({ url: this.href, filename: this.download });
      void result.catch(error => alert(error.message)); return;
    }
    return anchorClick.call(this);
  };
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: {
    writeText: text => call('clipboard.set', { text }), readText: () => call('clipboard.get'),
    read: async () => (await call('clipboard.read')).map(entry => ({
      types: Object.freeze([...entry.types]),
      async getType(type) {
        if (!entry.types.includes(type)) throw new DOMException('剪贴板没有此类型', 'NotFoundError');
        return new Blob([Uint8Array.from(atob(entry.data[type]), ch => ch.charCodeAt(0))], { type });
      }
    }))
  } });
  globalThis.open = url => { void tabs.create({ url: new URL(url, location.href).href }); return null; };
  addEventListener('click', event => {
    const a = event.target.closest?.('a[href]');
    if (a && /^https?:/.test(a.href) && (new URL(a.href).origin !== location.origin || a.target === '_blank')) { event.preventDefault(); void tabs.create({ url: a.href }); }
  }, true);
  addEventListener('error', error => { void call('log', { message: `${error.message} ${error.filename}:${error.lineno}` }).catch(() => {}); });
  addEventListener('unhandledrejection', error => { void call('log', { message: String(error.reason?.stack || error.reason) }).catch(() => {}); });
})();
