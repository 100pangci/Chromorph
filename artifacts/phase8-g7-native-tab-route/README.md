# Phase 8 G7 原生标签路径重构：真机证据（2026-12-13）

本目录记录 G7 重做的真机验收。管理页不再是任何形式的覆盖层：它是官方 Chrome
一个真实标签自身的 `NativePage`，由 `TabDelegateFactory.createNativePage` 的
结构性接缝安装，内容、地址栏、标题、导航历史、缩略图、冻结/恢复与销毁全部由
Chrome 自己的标签生命周期负责。运行时上游 `ExtensionsUI` 的真实 `WebContents`
渲染进该页面的 `TextureView`，触摸与按键经鉴权 Binder 会话转交给运行时
`EventForwarder`。

## 设备与制品

- 设备：Lenovo `22127RK46C`，Android 17 / SDK 37，1440×3200（density 540）。
- 宿主：`com.android.chrome` 158.0.8127.107（官方签名，未重打包）。
- 运行时 APK：`ChromorphExtensionRuntime.apk`，211,727,907 B，
  sha256 `2c99e8f23b2c7d4e83ca0ededb9665a00cbeb210845f068b2466ad7178b7d0f2`。
- Loader：`cem-loader-2.0.0-alpha1-release.apk`，666,784 B，
  sha256 `e77ecceae9738077e150f80c70d5bc93c0d12632924fd565162d782dc8f468d3`。
- 宿主 pin：`builds/engine/extension-apk-arm64/host.properties`
  （`engine_build_id=chromorph-extension-runtime-g5-159`，protocol 1）。

## 本轮修复

1. **详情页系统 Back 直接退出/不返回列表**。`NativePage` 的
   `reload()`/`download()`/`notifyHidingWithBack()` 在宿主里是三个同形状的无参
   void 混淆槽，原实现一律当成刷新并重载运行时页面，反向覆盖宿主刚提交的历史。
   现改为 200 ms 延迟刷新：宿主在窗口内发生路由变化（真实 Back/Forward）即取消，
   普通刷新（无后续导航）才执行；新建代理时保留仍存活的运行时页面并
   `updateUrl` 到宿主提交的路由。`?id=` 详情路由也因此在冷启动恢复后仍可 Back
   回列表。
2. **标签卡黑色缩略图**。`TextureView` 不参与软件绘制，宿主的缩略图回退
   `View.draw(Canvas)` 只能得到背景。页面根 `FrameLayout` 现在在软件 Canvas 上
   直接绘制纹理的最后一帧；硬件渲染路径不变。宿主的
   `InvalidationAwareThumbnailProvider` 形状接口也会在任意宿主原生页
   （如新标签页）被工厂创建时被结构发现，后续代理会同时实现该接口。截图中两个
   Extensions 标签卡都显示真实页面内容；切换激活后旧的黑色卡片也会刷新。
3. **IPC 限流饥饿**。会话恢复时 20+ 标签的 `tabs.onCreated/onUpdated/onActivated`
   事件与页面控制请求共用 200 req/s 预算，导致
   `extensions page open failed: request rate exceeded`。`IpcPeer` 现为
   `engine.event.broadcast` 设独立 400 req/s 窗口，控制请求保持 200 req/s，
   两者都有界。本构型 22 标签冷启动复验 0 次限流错误，全部事件送达。
4. **恢复工厂类差异**。恢复标签时从该标签自身的 `mDelegateFactory` 读取真实
   工厂实现类并挂钩，工厂方法按签名匹配；覆盖了不同进程分别使用 `vbc`/`pbs`
   实现类的情况。冷启动恢复不再出现空白页。
5. **诊断清理**。移除了 `maybeShowNativePage`/`handleDidFinishNavigation`/
   `callerTrace` 临时诊断钩子、工厂入口日志和每 100 ms 重复的探针日志；
   `invokeDefault` 不可用只记录一次。

## 真机验收（截图与对应）

| 验收项 | 结果 | 证据 |
| --- | --- | --- |
| 冷启动恢复详情路由（`?id=`）并显示上游页面 | 通过 | `cold-start-details-route.png` |
| 列表 → Details（pushState 镜像成宿主导航条目） | 通过 | `details.png` |
| 系统 Back：详情 → 列表（不再退出 Chrome） | 通过 | `back-to-list.png` |
| Chrome 菜单 → 前进：列表 → 详情 | 通过 | `forward-to-details.png` |
| Chrome 刷新在详情路由执行运行时 reload，路由不丢 | 通过 | `chrome-refresh-on-details.png` |
| 冷启动恢复后 Back：详情 → 列表 | 通过 | `back-after-cold-restore.png` |
| 横屏旋转：surface 重挂 3080×1128，路由保持 | 通过 | `landscape.png` |
| 标签切换器缩略图为真实页面内容（两张 Extensions 卡） | 通过 | `thumbnail-tab-switcher.png` |
| 激活旧黑卡再切走后缩略图刷新 | 通过 | `thumbnail-after-reactivation.png` |
| 地址栏首帧为空/原生页状态、标题 "Extensions" | 通过 | 见日志与截图 |
| 系统 Back 在列表根上按 Chrome 原生行为最小化/退出 | 通过 | 日志 `proxy destroyed; runtime page kept` 后恢复 |

日志：`logcat.txt`（`CEM:*`，含安装、恢复、镜像路由、页面打开、缩略图解析与
事件送达）。缩略图两张截图取自同一绘制实现的上一轮构建（本轮仅清理了诊断与
限流，绘制代码未变）。

## 未覆盖 / 已知缺口

- **IME 软键盘**：`TextureView` 没有 `InputConnection`，页面内搜索框获得焦点时
  不弹出 Gboard（`page-search-no-ime.png`）。硬件按键（`input text`）可用。
  完整修复需要宿主到运行时的跨进程 IME 通道，本轮未实现。
- **无障碍语义**：页面根仅设置 content description，纹理内容没有真实的
  Android 可访问性节点。
- **运行时界面语言**：运行时只打包 en-US pak，页面与扩展菜单正文为英文，
  而 loader 注入的菜单标题/底部为中文；需按宿主/系统语言打包 zh-CN 资源并
  配置运行时 locale。
- **动态工具栏**：Chrome 不会因原生页内部滚动而隐藏地址栏（与上游原生页一致），
  页面内容自身滚动正常。
- 多标签独立路由、关闭后重开、IME 文本选择和真实第三方扩展仍待后续验收。
