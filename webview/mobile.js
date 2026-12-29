(function installAndroidLayout() {
  const start = () => {
    if (globalThis.BJTU_ANDROID_BACKGROUND) return;
    if (location.pathname === '/modules/chatroom/chat.html') {
      document.documentElement.classList.add('android-chatroom-root');
      document.body.classList.add('android-chatroom');
    }
    const configureChatroom = () => {
      const signaling = document.getElementById('chatroomSignalingUrl');
      if (!signaling) return false;
      signaling.placeholder = 'ws://电脑的局域网IP:1897/chatroom';
      const hint = document.createElement('div');
      hint.className = 'tip';
      hint.textContent = '请连接电脑上的 BJTUCA-chatroom，例如 ws://192.168.1.10:1897/chatroom。127.0.0.1 指手机自身。开启“后台保持在线并接收消息”后，应用通过前台服务保持连接，请允许通知。划掉任务、系统休眠或断网可能中断接收。手机仅支持接收屏幕共享。';
      signaling.parentElement.after(hint);
      return true;
    };
    if (location.pathname === '/modules/chatroom/chat.html' && !configureChatroom()) {
      const observer = new MutationObserver(() => { if (configureChatroom()) observer.disconnect(); });
      observer.observe(document.body, {childList:true,subtree:true});
      addEventListener('pagehide', () => observer.disconnect(), {once:true});
    }
    if (document.querySelector('.layout-container > .right-column')) {
      document.body.classList.add('android-workbench');
      document.documentElement.classList.add('android-workbench-root');
      let lastModule = '';
      document.addEventListener('pointerdown', event => {
        const view = event.target.closest?.('.fullscreen-module-window[data-module]');
        if (view) lastModule = view.dataset.module;
        const button = event.target.closest?.('button[id$="-fullscreen-button"]');
        if (button) lastModule = button.id.replace(/-fullscreen-button$/, '');
      }, true);
      AndroidRuntime.handleBack = () => {
        const preview = document.querySelector('.android-file-preview[open]');
        if (preview) { preview.close(); return true; }
        const windows = [...document.querySelectorAll('.fullscreen-module-window[data-module], #sso-system-section')]
          .filter(view => !view.hidden && !view.closest('[inert]') && view.getClientRects().length);
        if (!windows.length) return false;
        // Repeated presses while the close animation runs must not exit the app.
        const layer = view => Number((view.closest('.fullscreen-module-portrait-group') || view).style.zIndex) || 0;
        const view = windows.reduce((top, current) => {
          if (layer(current) !== layer(top)) return layer(current) > layer(top) ? current : top;
          return top.dataset.module === lastModule ? top : current;
        });
        if (view.dataset.closing === '1') return true;
        if (view.id === 'chatroom-module-window') {
          const chat = view.querySelector('.fullscreen-module-window-body > iframe')?.contentWindow;
          if (chat?.returnToConversationList?.()) return true;
          const back = chat?.document.getElementById('conversation-back');
          if (back?.getClientRects().length) { back.click(); return true; }
        }
        const close = view.querySelector(':scope > .section-title .fullscreen-module-window-close');
        if (!close) return false;
        close.click(); return true;
      };
      void (async () => {
        await globalThis.BjtuModuleRegistry?.ready;
        if (!await globalThis.__bjtuVeAppReady) throw new Error('Android 工作台模块未能启动');
        await AndroidRuntime.call('app.ready');
      })().catch(error => AndroidRuntime.call('log', { message: String(error.stack || error) }));
    }
    // Native transport has no arbitrary directory installation/update workflow.
    for (const input of document.querySelectorAll('[id*="AutoUpdate"],#updateDirectoryStartupCheckEnabled,#groupExtensionTabsEnabled')) {
      const row = input.closest('label') || input.parentElement; if (row) row.hidden = true;
    }
  };
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start, { once: true }); else start();
})();
