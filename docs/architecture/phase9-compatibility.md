# Phase 9 通用扩展兼容性

## 9.0 基线与判定

审计以 `origin/main@a8a3b12` 及其直接后继 `8a648c0` 为基线。后者包含设备已验证的只读库与内核版本修复。开发分支为 `phase9/compatibility`。Chromium `dddaafb376caed960222ec039fe068737c3bb2db`、Thorium `95f35c9152e0f8ee83f9d9d795a6aa59663377e4` 与锁文件相符。Thorium 的 Android 扩展开关及 UI 补丁作用于构建树，无法为已发布的宿主 renderer 增补扩展观察器。

下表描述**进入 9.0 时**的能力。已验证仅指行内限定的验收项。证据来自 [8.6 生产真机](../../artifacts/official-chrome-phase86.json)、[保留数据升级](../../artifacts/official-chrome-phase86-in-place-upgrade.json)、[8.4 并发](../../artifacts/official-chrome-phase84-recheck.json)、[8.2 交互](../../artifacts/official-chrome-g82-159-device.json)、[G5](../../artifacts/official-chrome-m2.json) 与 [G8](../../artifacts/phase8-extension-g8-crx-install.json)。旧证据不得作为新制品回归结论。

| 能力与限定条件 | 分类 | 依据与下一项验证 |
| --- | --- | --- |
| 本地 CRX3 选包、取消、拒绝篡改和降级、更新提权停用与重新批准 | 已完整实现并真机验证 | 8.6 同密钥夹具，系统文件选择器、CrxInstaller、上游警告 |
| 管理页 NativePage、工具栏、菜单、Popup、扩展前台自有标签、IME、选择与 AX | 已实现但部分兼容 | 8.2–8.6 的具体操作，未覆盖所有链接、布局与多窗口 |
| 普通活动主文档，两个扩展独立 ISOLATED 世界及同扩展 JSON | 已实现但部分兼容 | 宿主 RFH 挑战与 V8 uniqueId，现有传输只接部分 runtime 方法 |
| 早于网页首段脚本的 document_start | 当前技术条件下无法可靠支持 | 宿主无 ExtensionFrameHelper，提交后证明晚于解析开始 |
| document_end、document_idle、MAIN | 宿主具备，但尚未嫁接 | Blink 有带 frame 和 loader 的生命周期通知与默认上下文，必须证明同一文档 |
| register/update/unregisterContentScripts、持久化 | 上游运行时具备，宿主连接缺失 | UserScriptManager 和 SCRIPTS StateStore 已构造，Prepare 只读清单 |
| executeScript、insertCSS、removeCSS、MV2 tabs 对应接口、清单 CSS | 需要结构性重构 | scripting_utils 的 ScriptExecutor 需要真实 WebContents 和逐帧结果，CSS 需保留 origin、样式表键与撤销语义 |
| 主框架 tabId、documentId、导航代次、刷新、同文档 SPA | 已实现但部分兼容 | NavigationHandle 与 CommitInfo，重载换文档，同文档保留，需覆盖晚到提交与进程退出 |
| 同进程 iframe、嵌套树和 getAllFrames | 已实现但部分兼容 | HostFrameQuery 与 HostFrameTree 只读枚举，未向子框架投递 |
| all_frames、跨域、OOPIF、about:blank、srcdoc、两类来源回退 | 需要结构性重构 | 需逐 RFH 与会话证明、真实祖先及发起来源，不能用父 URL 推算 |
| 重定向、前后退、BFCache 恢复、renderer 重建 | 宿主具备，但尚未嫁接 | 需关联提交、原文档恢复和上下文失效，区分恢复与重建 |
| runtime.sendMessage、connect、Port、tabs.sendMessage、sender | 已实现但部分兼容 | MessageService 与 HostPort，主框架同扩展、超时和旧文档拒绝 |
| tabs.connect、多框架消息、跨扩展与 externally_connectable | 需要结构性重构 | HostContentReceiver 限一个接收端，须保留原生 sender、外部授权和端口断开 |
| MV3 Worker 冷启动、唤醒、storage.local、离线 sync | 已实现但部分兼容 | G4/G5/G8，空闲回收及事件重放待证，离线 sync 不连接账号 |
| storage.session、alarms | 已实现但未验证 | 上游 API 路径，尚需当前双包的清除、唤醒与重启对照 |
| MV2 后台页、事件页、options page | 上游运行时具备，宿主连接缺失 | 核对实际启用策略、后台宿主与自有页面委派，不跳过版本策略 |
| permissions、host_permissions、activeTab、无痕隔离 | 已实现但部分兼容 | 菜单的三态决策与脚本路径有差异，缺少可靠的临时授权时拒绝 |
| tabs、windows、webNavigation | 已实现但部分兼容 | 普通窗口、有限查询、前台自有标签与事件子集，需补全真实字段和导航事件 |
| contextMenus | 需要结构性重构 | MenuManager 与宿主 Android 菜单委派，不能引入浏览器产品目标 |
| DNR 静态 block、allow、redirect | 已实现但部分兼容 | G5 和 M8 只验证 loopback，当前按扩展取首个动作 |
| 动态和会话规则、modifyHeaders、多扩展仲裁、公网 HTTP(S) 与网络服务恢复 | 需要结构性重构 | 需真实请求、响应、发起源、tab、frame 和 RulesetManager 全局决策，不能扩大现有 Fetch 匹配范围代替 |
| CWS 页面与授权、自动更新及权限提升后的回滚 | 当前技术条件下无法可靠支持 | webstorePrivate 显式拒绝，缺可信服务、安装来源与更新后端，保留本地签名路径 |

## 执行顺序与安全边界

1. 先区分待授权与已授权。锁定版 `extensions/common/permissions/permissions_data.cc` 的 `CanRunContentScriptOnPage` 也接受 `kWithheld`。没有上游请求许可的交互时，只有 `PageAccess::kAllowed` 可交付文件和消息。静态脚本用 `GetContentScriptAccess`，动态脚本按 `renderer/user_script_set.cc` 使用显式主机权限。
2. 以 `extensions/renderer/script_injection_manager.cc` 的新文档、根元素、DOMContentLoaded 完成及 idle 调度为参照。上游 idle 由渲染器空闲回调与延迟任务竞争。宿主可观察 Blink 的 DOMContentLoaded 和 load，不能据此宣称同一调度。禁止预装可在未来未知文档执行的特权源码、关闭 CSP 或用时间窗判断导航身份。
3. 先在同一个已证明的 frame、loader、上下文和 IPC 代次内验证分阶段投递、撤权、销毁及同文档导航，再扩展至逐帧能力。MAIN 不得获得交换端点。对不确定的 frame、origin 或新旧代次拒绝投递。
4. [签名包离线核验](../../artifacts/phase9-original-inputs.json)中两份 MV3 包都没有静态内容脚本。Violentmonkey 2.50.0 声明 userScripts，必须独立验证上游用户开关、执行世界及 GM 行为。uBlock Origin Lite 2026.1218.1630 声明 57 组规则，清单数量不能证明实际加载或网络效果。核验使用 Google 更新服务返回的原始字节、CRX3 signed header 与各签名公钥，复核扩展 ID 与公钥摘要的关系，不产生商店授权。
5. 生产构建复用独立的开发缓存副本，严格检查 GN 闭包、补丁、ACL 和签名。正式签名、版本、发行工作流和缓存控制器保持原样。若将来需强制配对新的内容合同，须将能力协商与最低可用构建交给发行工程集成。
