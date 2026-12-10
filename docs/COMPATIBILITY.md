# 扩展兼容性矩阵

本文只记录**实际发生并被验证**的兼容性事实。安装成功不等于兼容；进入 registry 不等于可运行；夹具通过不等于第三方扩展可用。

**基线**：参考运行时 `org.cem.reference`（Chromium `159.0.8154.58` + `android-extensions-support` 最小补丁栈），2026-12-09 真机验收。官方 Chrome 不编译扩展系统，因此官方 Chrome 列全部为“不适用”。

## 1. 状态词表

| 状态 | 判定 |
|---|---|
| 已获得源码 | 仓库中存在可构建的扩展源码或可从官方渠道获取的 CRX |
| 已安装 | 扩展文件到达设备安装路径；**不**代表被 Chromium 接受 |
| 已加载 | 扩展出现在浏览器 target/进程模型中 |
| 已初始化 | 扩展的 registry 条目、权限、事件监听器就绪 |
| 已运行 | content script/service worker 实际执行并产生可观测副作用 |
| 已功能验收 | 该扩展的核心用户功能按验收脚本通过 |

## 2. 内置夹具与运行时 PoC（非第三方）

| 对象 | 已安装 | 已加载 | 已初始化 | 已运行 | 已功能验收 | 证据 |
|---|---|---|---|---|---|---|
| acceptance fixture（MV3 + content script + SW messaging + storage） | ✅ | ✅ | ✅ registry ENABLED | ✅ isolated world、echo、storage 往返 | ✅ 45/45 required checks | `docs/STATUS.md` §8.2 |
| DNR fixture（静态规则 block/allow/redirect） | ✅ | ✅ | ✅ registry | ✅ 真实 fetch 被阻断/放行/重定向 | ✅ 含禁用对照 | `docs/STATUS.md` §8.3 |
| tabs fixture（tabs 事件 → MV3 SW） | ✅ | ✅ | ✅ registry | ✅ created/activated/updated/removed | ✅ id 匹配 | `docs/STATUS.md` §8.3 |

## 3. 第三方扩展（按任务书验收顺序）

| 顺序 | 扩展 | 已安装 | 已加载 | 已初始化 | 已运行 | 已功能验收 | 说明 |
|---|---|---|---|---|---|---|---|
| 1 | 简单 Content Script 扩展 | ❌ | ❌ | ❌ | ❌ | ❌ | 内置夹具覆盖了同类机制，但不等同第三方包 |
| 2 | 简单 Popup 扩展 | ❌ | ❌ | ❌ | ❌ | ❌ | popup 渲染为 host-renderer，未实现 |
| 3 | Stylus | ❌ | ❌ | ❌ | ❌ | ❌ | 未获取、未安装、未验收 |
| 4 | Tampermonkey / Violentmonkey | ❌ | ❌ | ❌ | ❌ | ❌ | 未获取、未安装、未验收 |
| 5 | AdGuard | ❌ | ❌ | ❌ | ❌ | ❌ | 未获取、未安装、未验收；DNR PoC 只证明机制，不证明该扩展 |
| 6 | uBlock Origin Lite | ❌ | ❌ | ❌ | ❌ | ❌ | 未获取、未安装、未验收；静态 DNR 机制已验证，扩展本身未验证 |
| 7 | Bitwarden | ❌ | ❌ | ❌ | ❌ | ❌ | 未获取、未安装、未验收 |

**结论**：截至 2026-12-09，**没有任何第三方扩展通过验收**。参考运行时的夹具与 PoC 证明的是上游 M159 扩展系统的子集能力，不是这些扩展的兼容性。任何“安装成功”“出现在列表里”的说法都不构成通过。

## 4. 官方 Chrome

| 能力 | 状态 |
|---|---|
| 扩展系统编译 | ❌（`enable_extensions_core=false`） |
| 扩展 C++ 符号导出 | ❌（实测 0 个） |
| 引擎 `.so` 加载进官方 Chrome | ❌（已放弃；改为独立引擎宿主 + IPC） |
| 浏览器原生扩展 UI/registry | ❌（158 实测全部缺失） |
| 能力框架（身份/状态/证据/报告） | ✅ 已实现并构建（JVM 108 断言） |
| `webcontents.is_incognito` / `is_destroyed` provider | ✅ DEX 常量已用 baksmali/dexdump 在 158 上复核；未接活体 WebContents 探针，状态停在 RESOLVED，不冒充 AVAILABLE |
| 生产 IPC 客户端（Binder + 帧协议） | ✅ 真机握手成功（2026-12-10，session `0ef2b195…`，协议 1，14 项引擎能力） |
| 独立引擎宿主传输 | ✅ 真机 bind/HELLO/HELLO_ACK 全链路；原生运行时未嵌入：engine.health/runtime_state DEGRADED，扩展能力如实 UNSUPPORTED |
| 方案 B 宿主嫁接（扩展能力） | ❌ 仍依赖引擎运行时嵌入 |
