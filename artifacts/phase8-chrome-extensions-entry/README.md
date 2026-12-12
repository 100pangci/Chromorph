# Phase 8 G7：chrome://extensions 宿主入口真机证据

日期：2026-12-13
设备：Redmi socrates（22127RK46C），Android 16，官方 Chrome 158.0.8127.107
运行时构建：`chromorph-extension-runtime-g5-159`（APK 212 MB，
sha256 `5b300e3d138d462a0c55aa31e563ec82c62df76deb94fed6b966d02141a155c2`）
Loader：`cem-loader-2.0.0-alpha1-debug.apk`
（sha256 `a5cb6452d094eb88cc13405355c854ceebc69b76356c5e77765c414a141507cf`）

## 结论

官方 Chrome 内不存在原生 chrome://extensions。本轮在中间层造出完整入口：
Chrome 自己的标签真实导航到 `chrome://extensions/`（缓存提交
`ERR_INVALID_URL`，地址栏与历史保留该 URL），loader 通过 JNI 锁定的
`TabImpl.getUrl()` 观察到活动标签 URL，再把运行时中的真实上游管理页
（Thorium M159 的 HTML/JS/CSS + 真实 `ExtensionRegistry` /
`developerPrivate`）绘制在标签内容区（Chrome 工具栏下方）。没有第二套
浏览器、没有 WebView、没有自绘管理页。

四条链路均已真机验证：

1. **地址栏输入** `chrome://extensions` → 上游管理页在 Chrome 内容区打开，
   地址栏保留 `chrome://extensions/`（窄地址栏显示 `chrome://ex…`）。
2. **返回键** → 关闭覆盖页并把按键交还 Chrome；Chrome 自己的历史回到
   上一页（截图地址栏为 `example.com`）。
3. **扩展菜单 → 管理扩展程序** → 通过真实 `TabImpl.loadUrl(LoadUrlParams)`
   导航当前标签（地址栏显示 chrome://extensions），页面随后打开。
4. **扩展菜单行 → 管理此扩展程序** → 导航到
   `chrome://extensions/?id=<id>`，上游页面路由（extensions.js
   `GetCurrentPage`）直接渲染该扩展详情视图。自造的 BottomSheet「详情」
   已删除。

复核后又补了两项回归并真机验证：

5. **标签切回同一 URL 重开**：页面标签失去活动状态时清除其已通知记录，
   切回时即使 URL 未变化也会重新打开页面（`switch-back-reopens.png`）。
6. **焦点丢失不再误判返回**：真实返回由 PopupWindow 自身窗口的
   `OnBackInvokedCallback`（API 33+，overlay 优先级）标记；Chrome 菜单等
   抢走焦点导致的关闭只收起覆盖层，不改写 Chrome 历史。点击 Chrome 菜单
   后地址栏仍保留 `chrome://extensions/`，错误页位于覆盖层下方
   （`focus-loss-keeps-url.png`）。

## 机制

- `HostTabBridge` 在原有 TabImpl 构造函数/JNI getter 表面之上，新增
  `loadUrl` 形状解析（单参数简单名 `LoadUrlParams`；Chrome 158 实际保留
  的是 `(int,GURL)` / `(String,int)` / `(GURL)` 构造函数，本轮实测选中
  `(int,GURL)`，kind=4）与活动标签 URL 监听流。无任何硬编码方法名、序号
  或偏移。
- `ChromeExtensionsEntry` 订阅活动标签 URL：进入 `chrome://extensions`
  时打开覆盖页，离开时关闭；引擎会话未附着时按 700 ms 退避重试（上限
  10 次），避免 Chrome 启动恢复标签早于 Binder 会话。打开请求有进程级
  in-flight 去重，宿主导航目标已离开时迟到的页面结果会被关闭而不是显示；
  标签变非活动时清除其 URL 通知记录，保证切回同 URL 的重开。
- `ExtensionsPageWindow` 通过资源条目名 `control_container` /
  `toolbar_container` / `toolbar` 特征匹配计算工具栏底边，把
  `PopupWindow` 精确放在内容区；Chrome 工具栏与地址栏保持可见、可交互。
- 系统预测性返回由 PopupWindow 自身回调关闭窗口，`onDismiss` 检测到
  标签仍停在 chrome://extensions 时把 back 交还 Activity，由 Chrome
  自己的 back stack 处理。

## 复现

```sh
python3 -I tools/build/build_extension_apk.py --jobs 8
python3 -I tools/build/build_module.py --debug \
  --engine-host-pin builds/engine/extension-apk-arm64/host.properties
adb install -r builds/engine/extension-apk-arm64/apks/ChromorphExtensionRuntime.apk
adb install -r builds/cem-module/cem-loader-2.0.0-alpha1-debug.apk
adb shell am force-stop com.android.chrome
adb shell am start -a android.intent.action.VIEW -d https://example.com com.android.chrome
# 地址栏输入 chrome://extensions，或扩展菜单 → 管理扩展程序
```

## 证据

- `manual-omnibox-entry.png`：地址栏输入后的上游管理页（Chrome 工具栏可见）。
- `back-returns-to-host-page.png`：返回后 Chrome 回到 example.com。
- `menu-manage-extensions.png`：菜单入口的真实导航 + 页面。
- `menu-manage-this-extension-details.png`：`?id=` 深链直达上游详情。
- `switch-back-reopens.png`：切到新标签再切回 `chrome://extensions` 后页面重开。
- `focus-loss-keeps-url.png`：Chrome 菜单抢焦点后覆盖层收起，地址栏仍为
  `chrome://extensions/`，未发生回退。
- `logcat.txt`：导航解析/请求、页面打开/关闭与真实返回标记。

## 未覆盖 / 限制

- chrome://extensions 不是官方 Chrome 的原生 tab 内容：错误页仍存在于
  覆盖层下方；地址栏由 Chrome 原生显示并保留真实 URL。
- 页面内部的 `history.replaceState` 路由（?id= 等）不会同步回 Chrome
  地址栏（浏览期间地址栏保持进入时的 URL）。
- 覆盖层是聚焦的 PopupWindow：Chrome 主菜单等窗口获得焦点时会被系统收起
  （不回退、URL 不变），需要从扩展入口重新打开；这是独立窗口承载的已知
  边界，后续可改为直接挂入 Chrome 内容视图层级。
- 卸载确认仍走 loader 的宿主对话框（运行时 `ConfirmExtensionUninstall`
  仍 fail-closed），属于 G8 安装/确认通道的后续工作。
- Chrome 后续版本若改变 TabImpl/加载参数形状，按形状解析会自动适配或
  记录 gap；不猜测混淆名。
