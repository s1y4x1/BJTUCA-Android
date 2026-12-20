(async () => {
  for (const name of ['BjtuVeLoginService', 'BjtuVeHomeworkCore', 'BjtuSsoSystemInternals', 'BjtuMailSystemInternals', 'BjtuAcademicSystemInternals']) {
    if (!globalThis[name]) throw new Error(`Android 后台必需模块未就绪：${name}`);
  }
  await chrome.storage.local.set({ platformEnabled: { ve: true }, casLoginPlatform: 'SSO',
    updateDirectoryStartupCheckEnabled: false, backgroundAutoUpdateEnabled: false });
  await AndroidRuntime.ready;
  await AndroidRuntime.call('background.ready');
  AndroidRuntime.emit('runtime.onStartup');
})().catch(error => AndroidRuntime.call('log', { message: String(error.stack || error) }));
