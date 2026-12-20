# BJTUCA Android

[下载最新 APK](https://github.com/s1y4x1/BJTUCA-Android/releases/latest) · [课程助手扩展](https://github.com/s1y4x1/BJTU-course-assistant)

构建前请将扩展仓库放在项目相对路径 `../../.crx/BJTU-course-assistant`，或设置环境变量 `BJTU_EXTENSION_ROOT` 指向扩展根目录。

当前 Android App 使用系统 WebView，APK 仅包含 Android 原生桥、运行时适配层、更新组件和启动图标。首次使用时下载扩展 ZIP，在手机端适配后进入课程助手工作台；不再把扩展业务代码打包进 APK。

支持智慧课程平台、SSO、教务、邮件、验证码及局域网聊天室模块；不启用旧 CAS 登录、智慧课程平台登录面板注入、MJ、API、Qwen、local-bridge、updater 及其他课程平台。

## 局域网聊天室

从旧 APK 覆盖安装后，如果首页和扩展选项都没有聊天室，请在 Android 顶栏点「更新」。如果扩展已是最新版本，选择「重新下载并安装」，用新版运行层重新适配资源，无需清除应用数据。

电脑先运行 `bjtuca chatroom`，手机与电脑连接同一局域网。在聊天室设置中填写电脑的服务器地址，例如 `ws://192.168.1.10:1897/chatroom`，不要填写手机自身的 `127.0.0.1`。电脑需允许防火墙放行该端口。

复用扩展的公共群聊、私聊、好友、消息与文件传输协议；直连失败时可使用服务器加密中转。收到的文件可在聊天室预览，另存通过 Android 文件保存界面完成；未授权扩展目录时由浏览器私有存储保留接收文件。返回键可先关闭聊天室浮窗。

在聊天室设置中开启「后台保持在线并接收消息」（默认关闭）后，会通过 Android 前台服务维持连接，可在常驻通知中关闭。系统休眠、断网或划掉任务仍可能中断连接。手机可观看共享屏幕，不支持主动共享。

## 一键构建、检查、安装和启动

双击本目录的 `run.cmd`。它会检测 JDK、执行网络层单元测试、构建 APK、检查打包资源和签名；如果恰好连接一台已授权 USB 调试的 Android 设备，会覆盖安装并启动。不自动卸载或清除数据。无设备时保留可安装 APK。

```powershell
# 仅构建和验证
.\tools\workflow.ps1 -NoInstall -NoPublish

# 同时执行浏览器业务/竖屏测试（测试数据全部是模拟数据，不会访问校园接口）
.\tools\workflow.ps1 -NoInstall -NoPublish -BrowserTest

# 多设备时指定序列号
.\tools\workflow.ps1 -Device SERIAL
```

依赖：Node.js、JDK 17+、Android SDK（当前工程编译 SDK 37.2）、Build Tools、系统 WebView；本机可自动使用 Android Studio 的 JBR。构建使用随项目提供的 Gradle Wrapper。JDK 可通过 `-JavaHome` 指定，SDK 从环境变量或 `local.properties` 读取。

浏览器测试需要 Playwright 和本机 Edge。可以在本目录 `npm install --no-save --package-lock=false playwright`，或设置 `PLAYWRIGHT_MODULE` 指向已有的 Playwright 模块。该模块只用于开发测试，不会打进 APK。`BROWSER_CHANNEL` 可覆盖测试浏览器 channel。

输出：`app/build/outputs/apk/debug/app-debug.apk`，同时保留一份 `.apk/BJTUCA-v<App版本>.apk`，例如 `.apk/BJTUCA-v1.2.0.apk`。扩展版本独立于 APK；直接执行 Gradle `:app:assembleDebug` 也会生成这份副本。一键工作流额外检查两份文件的 SHA256 一致，`clean` 不清除 `.apk/` 和旧方案 `backups/`。

App 版本和 Android 安装版本码独立维护于 `version.json`。扩展版本读取已安装扩展的 Manifest。以后发布 APK 应递增 `versionCode`，不要将其重置为语义版本数字。

工作台打开邮件或教务浮窗时，Android 系统返回键先关闭最近操作的浮窗，并沿用原关闭动画；认证浮窗按原有规则随之关闭。关闭动画期间的重复返回不会退出应用。没有这些浮窗时，才执行网页返回或退出应用。

最低 Android 8.0，要求系统 WebView 支持安全的 WebMessageListener；旧版本 WebView 需要先更新。

## 文件边界和更新方式

手机通过 `https://s1y4x1.github.io/release.json` 获取 `ver`、`url`、名称和更新说明，下载 HTTPS ZIP 后，在应用私有目录 `files/extensions/<安装ID>/` 解压受支持的核心与模块。`ExtensionAdapter.java` 在手机上完成 HTML 注入、后台脚本拆分、触摸事件适配及平台裁剪；固定替换规则由 `adapter/patches.json` 管理。`tools/prepare-extension.mjs` 仅生成桌面测试参照副本，不再参与 APK 资源打包；它与手机端共用补丁清单。

顶部「更新」按钮可以手动检查。应用在前台时每 5 分钟检查一次，返回应用时也会检查（间隔不足 5 分钟不重复），发现新版本后提示，用户确认才下载。关闭应用进程后不执行检查。首次使用无扩展代码时需联网下载安装，下载失败可重试；已安装版本可离线启动。

工作台和后台完成启动验证后会立即检查更新，不必等待周期计时器。Android 没有启用桌面 updater 模块：文件系统授权、浏览器重载和模块目录管理仍由原生更新器替代。原生网络事件和异步结果在生产线程序列化为不可变字符串，再交给主线程发送，不跨线程共享可变 JSONObject。

应用本体从 GitHub Releases 检查更新，不再读取 release.json 的 apk 字段。安装前验证包名、版本码和签名，最终安装由系统确认。

维护者更新 version.json 的版本和版本码、提交并推送 main 后，运行 `run.cmd` 自动构建、验证并发布 Release。只允许原签名证书，使用 Git Credential Manager 或 GH_TOKEN。使用 `-NoPublish` 跳过发布，`-NoInstall` 跳过设备安装。APK 位于 `.apk/`。

更新顺序为下载临时 ZIP → 在全新安装目录解压 → 校验 ZIP CRC、版本号与必需文件 → 应用适配规则 → 原子切换 `files/extensions/active.json` → 重新加载页面。旧版运行中的页面始终使用原目录，不混读新旧脚本。待新后台和工作台都报告启动成功后才确认新版；若未确认就退出，下一次启动回退至前一目录。自动回退过的版本不再自动提示，可用「更新」手动重试。只保留当前和上一版，安装失败或断开不清除账号、IndexedDB、设置及系统下载文件。首次安装没有旧版可回退时，恢复下载入口。

不执行桌面 `clean` 清空应用数据的操作，不受桌面 `force` 标志强制安装；Android 始终等待确认。安装拒绝 ZIP 路径越界、重复路径、CRC 错误、版本不一致、超过 256 MiB 的下载和超过 512 MiB 的已选文件解压总量；下载及重定向仅允许项目受信任的 HTTPS 站点。不关闭 TLS 验证，不执行压缩包里的 Android 宿主代码。若上游改变了适配补丁的匹配点，会提示更新 Android 运行层并保留原版本，而非带错安装。原生 API、适配规则或浏览器内核能力的变化仍需更新 APK。

`tools/verify-native-adapter.mjs` 会编译并实际执行 APK 使用的 Java 适配器，对比旧方案产生的所有文件，并检查 ZIP 路径、模块过滤、进度和安全清理。传入 `--archive <ZIP>` 可直接测试远程更新包。Android 原生代码位于 `app/src/main/java/`，运行时位于 `webview/`。

脚本检查补丁原文是否仍存在；桌面代码变更导致补丁失效时会直接中止构建。桌面 `app.html` 不包含 Android 加载器。打包时由 `tools/prepare-extension.mjs` 的 `adapt()` 仅向 Android HTML 副本注入 `android/runtime.js`、`mobile.css` 和 `mobile.js`，且运行时脚本先于主题及业务脚本执行；不修改桌面源文件。

每次一键构建会清理 Android app 的旧构建产物，避免旧 Gecko 打包残留或增量 ZIP 空洞影响 APK 体积。

## 实现方式

- 本地页面通过 `https://bjtu-app.local/` 拦截读取应用私有安装目录，同一源提供 IndexedDB、Web Locks 和前后台共享环境。更新前后 origin 不变，不使用 `file://`，本地响应禁止缓存旧业务脚本。
- 隐藏的后台 WebView 加载所选模块的真实后台脚本；消息、异步响应、端口、存储变化和闹钟均由原生宿主转发。
- 原生桥只对本地 origin 注入（AndroidX WebKit `addWebMessageListener`），远程登录/邮件/教务页面没有原生桥权限。远程页面以独立应用内标签打开。
- App 图标在构建时直接复制扩展 Manifest 指定的最大尺寸 PNG，普通/圆形启动器图标与通知大/小图标共用原图；不修改仓库中的图标文件。通知小图标由 Android 按系统规范单色着色，大图标保留原图颜色。
- `fetch` 和 XHR 经独立 OkHttp 4.12 请求，替换旧 Android 系统 HttpURLConnection 实现；使用 HTTP/1.1 和短连接避免复用失效连接。处理跨域、GBK 原始字节、请求头规则、逐跳重定向，且与登录 WebView 共用 CookieManager。不忽略 TLS 证书错误。GET/HEAD 在连接意外断开时最多重试一次；登录和提交 POST 不自动重放。
- 上传按块写入 App 缓存再流式发送，支持进度/取消；下载通过 Android DownloadManager 保存至系统下载目录并返回状态。导出 Blob/JSON 使用系统“创建文档”选择器。
- 网络响应先落入临时文件，再以 64 KiB 分块提供给 JS ReadableStream，避免大响应完整 Base64/JSON 拷贝带来的 Java 堆峰值；断网、响应超限、取消和任务过多均返回可处理错误。网络/磁盘任务使用独立有界队列，取消请求不排在阻塞的网络任务之后。关闭页面或应用会取消请求并清理响应。
- 原生启动配置在主线程序列化为不可变快照，避免资源拦截线程与设置写入同时遍历 JSON。WebView 渲染进程退出会销毁失效视图并尝试恢复一次，连续退出停止重启并显示重试/日志入口。Java 崩溃堆栈持久保存；Android 11+ 的系统退出原因也会显示在“页面→运行日志”中。这不等于已确认用户设备的具体闪退原因，仍需真机日志。
- 剪贴板实现 `readText`、`writeText` 和 `read`，支持文本、HTML 以及系统剪贴板授权的图片/文件 URI。单次内容总量限制为 8 MiB，超限提示改用文件选择器；不请求任意文件访问权限。
- 颜色“跟随系统”读取 Android 深色模式，切换时实时通知所有本地页面；动画“跟随系统”读取 Android「动画程序时长缩放」，有效速度为其倒数（2×时长→0.5×速度），缩放为 0 时关闭动画。系统模式下速度控件只读，退出系统模式后恢复原先保存的手动速度。
- 学校 SSO 注销接口会从 HTTPS 重定向至同域 HTTP。Android 网络层仅对 `sso.bjtu.edu.cn` 的默认 HTTP 端口升级至 HTTPS，并保留路径、查询参数及正常注销流程，避免连接不可达的 80 端口。其他域名和非标准端口不受影响。
- 智慧课程平台保留账户切换、课程/作业/资源空间、作业提交、课件和回放相关业务代码。网页播放支持 Android 全屏视频。
- SSO 保留账户、SM2 加密登录、验证码交互；教务及邮件复用原有业务模块。认证/邮件/教务窗口直接使用扩展已有的竖屏分组、横屏浮窗和开关动画，不再由 Android 重挂载或单独改写其布局。竖屏工作台的上传/资源与课程区上下分栏、触摸拖动分隔条、课程区全屏及独立滚动适配仍保留。
- 监测闹钟和系统通知在 App 进程存活时运行。没有实现前台常驻服务；关闭或被系统终止后不能承诺继续检查。系统已经接手的下载独立运行。

## 当前验证范围

`tools/verify-assets.mjs` 检查适配副本的 JS 语法、HTML 脚本路径、排除模块和登录面板注入配置。`tools/verify-apk.ps1` 检查最终 APK 只有宿主运行层和补丁清单，不包含任何扩展业务目录或另一份浏览器内核。

`tools/smoke-webview.mjs` 在真实浏览器中加载完整前后台，模拟原生宿主及网络响应，验证：消息/回调/延迟响应、跨上下文存储、验证码 iframe 往返、GBK 登录响应、课程和作业查询、作业提交、multipart 上传、SSO 加密请求，以及 390px 竖屏下真实触摸滑动、拖动分隔条、全屏/还原和认证+邮件/教务面板。还验证连续网络失败后的可用性、分块响应/取消/空响应、文本及图片粘贴、深浅色与系统动画缩放变化、预览浮窗层级。截图输出至 `build/verification/`。`HttpTransportTest` 使用本地 MockWebServer 验证断线重试、POST 不重放、手动重定向和取消请求；`ResponseStoreTest` 验证分块内容、页面隔离、限额、断线/取消清理及关闭后的请求拒绝。这些是模拟业务测试，不能替代真机网络、Cookie 和平台行为验证。

尚需设备验证的重点：校园网/VPN 可达性、实际账户登录与 Cookie、验证码模型下载和识别、系统文件选择/下载、邮件及成绩/课表等接口、录播视频。没有已连接的设备或账户时不宣称这些已在真实平台验收。

桌面专属目录安装/自更新、浏览器侧栏/标签分组、自动网页 userscript 注册、旧 CAS 和本地程序桥接不在本版能力内。SSO 手动网页登录不自动捕获密码；可以在 App 的 SSO 面板保存账户并登录。

旧 Gecko 工程片段保存在 `gecko/` 及 `tools/prepare-gecko-extension.mjs`，不参与当前构建。
