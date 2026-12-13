# Phase 8 G7：chrome://extensions 标签内容区承载真机证据

日期：2026-12-13
设备：Redmi socrates（22127RK46C），Android 17／SDK 37，root + LSPosed
宿主：官方 Chrome `158.0.8127.107`（`812710704`，arm64-v8a）
运行时：`ChromorphExtensionRuntime.apk`，211,711,523 B，
sha256 `f848ef8e91c37da72ef050d172e5b5a7a642301f2f5d91b637ee2060799ab12e`
Loader：`cem-loader-2.0.0-alpha1-release.apk`，582,884 B，
sha256 `141adcac1c1558db822028eb80c4d3b0cbfb9d178110575b30874142bdeff6ba`
两者均为生产构建：APK 非 debuggable，运行时调用方 ACL 只含官方 Chrome，
Loader 已剥离验收资产与 `AcceptanceHarness`。

## 结论

`chrome://extensions` 不再由独立 `PopupWindow` 覆盖。上游管理页的
`SurfaceView` 作为活动自身 `android.R.id.content` 的子视图，放在 Chrome
工具栏下方；它与 Chrome 的地址栏、标签历史、菜单处于同一窗口，因此
聚焦地址栏、打开 Chrome 主菜单、软键盘出现都不会再让管理页消失。页面
仍是运行时进程中的真实 `WebContents`（Thorium M159 上游 HTML/JS/CSS +
真实 `ExtensionRegistry`/`developerPrivate`），没有 WebView、没有本地
页面副本、没有第二套浏览器。

本轮复核同时修复了承载常驻后暴露的一个真实缺陷：管理页已经显示时，
扩展菜单行内「管理此扩展程序」原先被 `open()` 的幂等早退忽略，`?id=`
详情页无法打开。现在 loader 通过
`engine.extensions.page op=navigate` 让同一个页面 `WebContents` 执行真实
导航（原生 `ChromorphPopup::Navigate`，仅管理页 host 接受，URL 必须是
`chrome://extensions`），Chrome 地址栏同步到 `?id=` 路由；从 `?id=` 按
宿主返回时页面又回到列表路由。

## 真机结果

| # | 操作 | 结果 |
| --- | --- | --- |
| 1 | 扩展菜单 →「管理扩展程序」 | Chrome 自身标签导航到 `chrome://extensions/`，上游页面在工具栏下方打开（`tabhost-page.png`） |
| 2 | 点击地址栏并弹出软键盘 | 管理页保持可见、随工具栏高度下移，不丢失（`tabhost-focus.png`） |
| 3 | 打开 Chrome 主菜单 | 菜单覆盖在页面上，管理页与地址栏均保留（`tabhost-chrome-menu.png`） |
| 4 | 地址栏输入 `chrome://extensions` 回车 | 页面打开，地址栏保留真实 URL（`tabhost-omnibox.png`） |
| 5 | 宿主返回 | 页面销毁，Chrome 历史回到 `example.com`（`tabhost-back.png`） |
| 6 | 扩展菜单行内「更多选项」→「管理此扩展程序」 | `?id=` 深链直达上游详情视图，地址栏同步（`tabhost-manage-deeplink.png`） |
| 7 | 从 `?id=` 按宿主返回 | 地址栏回到 `chrome://extensions/`，页面回到列表路由（`tabhost-deeplink-back.png`） |
| 8 | 横屏 / 竖屏切换 | 页面随内容区重新计算 inset 与 Surface 尺寸，无需重开（`tabhost-landscape.png`、`tabhost-portrait.png`） |
| 9 | 菜单开关扩展 | 第二行扩展 `enabled=false` → 状态「已停用」→ 重新启用「已启用」（日志 `extensions menu toggled`） |
| 10 | Chrome 进程重启 | 恢复的 `chrome://extensions` 标签重新承载管理页（日志 `hosted in tab content area`） |

日志：`logcat.txt`（已过滤 NativeObjectProbe 噪声，不含任何解锁凭据）。

## 机制

- Loader 把透明 `FrameLayout` 挂到宿主 `android.R.id.content`，内部
  `SurfaceView` 设 `setZOrderMediaOverlay(true)`；根视图不绘制背景，
  工具栏和内容区 inset 由 `HostToolbarAnchor.toolbarBottomOnScreen` 在
  `OnGlobalLayoutListener` 中实时计算。工具栏展开（地址栏编辑）和旋转
  都由同一监听器更新 padding，Surface 通过 `surfaceChanged` 重新 attach。
- 触摸、通用运动和按键仍经鉴权 Binder `CODE_POPUP_INPUT` 转发到运行时的
  真实 `EventForwarder`；没有新增输入通道。`Back`/`Escape` 返回
  `false`，交还 Chrome 的标签历史。
- 页面显示时再次进入同一入口只做幂等判断；不同 `?id=` 路由走
  `engine.extensions.page op=navigate`，页面不重建、Surface 不闪断。
- 视图 detach（Activity 重建或 Chrome 替换内容视图）时关闭运行时页面；
  宿主标签 URL 离开 `chrome://extensions` 时同样关闭。

## 复现

```sh
python3 -I tools/build/build_extension_apk.py --jobs 8
python3 -I tools/build/build_module.py --release \
  --engine-host-pin builds/engine/extension-apk-arm64/host.properties
adb install -r builds/engine/extension-apk-arm64/apks/ChromorphExtensionRuntime.apk
adb install -r builds/cem-module/cem-loader-2.0.0-alpha1-release.apk
adb shell am force-stop com.android.chrome
adb shell am start -n com.android.chrome/com.google.android.apps.chrome.Main
# 扩展菜单 → 管理扩展程序；或地址栏输入 chrome://extensions
```

## 未覆盖 / 限制

- 页面内部的 `history.replaceState` 路由（点击卡片内的 Details）不回写
  Chrome 地址栏；这是上游页面自己的路由，宿主地址栏仍显示进入时的 URL。
- 页面没有接入 IME：软键盘只服务 Chrome 地址栏/宿主输入框；页面按键
  事件仅在根视图持有焦点时转发。页面内文本输入仍受此限制。
- 卸载确认仍走 loader 的宿主对话框（运行时 `ConfirmExtensionUninstall`
  fail-closed），属于 G8 的后续工作。
- 无痕标签不承载管理页（与 G7 既有边界一致）。
