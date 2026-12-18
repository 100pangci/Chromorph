# 原生嫁接规范（Native Graft）

> **历史背景（2026-12-18 标注）**：本文的调用规则形成于 Phase 2 的 A2/JNI 嫁接研究，仍适用于 Loader 的原生 hook。文中的“本轮按指令不实施”等句子仅指当时阶段；Phase 8 生产路线为独立扩展运行时 + 鉴权 IPC（见[Phase 8 架构](architecture/phase8-extension-runtime.md)），不改变本文关于禁止硬编码、符号欺骗和绕过安全检查的规则。

本文规定 CEM 原生层**允许**做什么、**禁止**做什么，以及每条规则的实测依据。代码注释引用本文时，引用的是这些具体条款。

判定背景与证据分级见 `docs/NATIVE_FEASIBILITY.md`。本文只写规则。

---

## 1. 允许的调用机制

### 1.1 只调用宿主自己已注册的原生方法

唯一允许的调用形式：

1. 通过 `GetStaticMethodID`（或 `GetMethodID`）取宿主类上的原生方法。VM 会解析描述符，签名不符即返回 null 并挂起异常——这一步本身就是 ABI 校验。
2. 通过 `CallStatic*Method` / `Call*Method` 让 VM 完成实际调用。
3. 需要拿到函数指针时，从 `jmethodID`（即 `ArtMethod*`）中读取，并**校验它落在宿主的可执行映射内**，再直接调用。
4. 直接调用的结果**必须**与 VM 中介调用的结果一致；不一致就判为失败并停止。

**实测依据**（实测设备，Chrome 158.0.8127.107）：`J/N.ZJ(IJ)Z` 对普通标签页与隐身标签页分别返回 `false`/`true`，VM 中介调用与直接指针调用四次全部一致，函数指针 `0x77453f6be4` 位于 `0x773e081000-0x774a1b4000`。

### 1.2 句柄只能来自宿主

允许的句柄来源：

- 宿主 Java 对象的字段或访问器（如 `WebContentsImpl.getNativePointer()` / 其私有 `long` 字段）；
- 宿主自己传给我们回调的参数；
- 宿主 JNI 方法返回值中的指针。

**禁止**从以下来源计算句柄：orderfile 顺序、`.eh_frame_hdr` 边界、动态符号表偏移、指针扫描、对其它对象的算术。

### 1.3 生命周期只能由 Java 对象决定

宿主 158 的存活登记表 `GetAllocatedWebContentsAndroids()`（`content/browser/web_contents/web_contents_android.cc`）是**函数内 `static base::NoDestructor<std::unordered_set<...>>`**，没有导出符号，原生侧无法查询；159 的源码树里连这个登记表也已删除，句柄失效只能靠 Java 弱引用判断（见 `docs/NATIVE_FEASIBILITY.md` §3.3）。

因此：

- 持有 **Java 对象的弱引用**作为唯一所有权凭据；
- 弱引用清空后，对应的 `long` 句柄立即视为失效，不得再传入任何宿主方法；
- 不得为了"测试句柄是否仍有效"而把已失效句柄传给宿主——那会让宿主解引用已释放内存。

**实测**：探针已建立 `WeakReference` 并确认接线（`lifetime=wired(strong-ref-kept)`）；"死亡转换"未被强制触发，因为探针不拥有标签页。

---

## 2. 禁止的调用机制

| 做法 | 为什么禁止 |
|---|---|
| 调用 orderfile / `.eh_frame_hdr` 推断出的地址 | 这两个来源只提供边界与相对顺序，不提供"这个地址在这个构建里是哪个函数"。调用它属于方案 D |
| `dlopen` 第二份 `libchrome.so` | 会在一个进程里造出第二套 static 全局与第二个 PartitionAlloc |
| 按符号名 `dlsym` 未导出的 C++ 名 | 实测为 0；强行按偏移解析是方案 D |
| 跨版本混用 C++ 对象 | 布局与内联状态随版本变化，属于未定义行为 |
| 重复初始化宿主全局单例（`BrowserProcess`、`FeatureList`、Mojo 注册表） | 会让宿主进入不一致状态 |
| 全局关闭 CFI / 沙箱 / CSP / SOP 以"让注入成功" | 这是把宿主的进程内安全边界整体拆掉来换取一个未验证的调用点；既不是本项目的目标，也不能证明扩展系统可用。如果某个调用需要先禁用这些机制，该调用按 §1 就是不合格的 |
| 加载**其它浏览器**的 `libchrome.so`（Titanium/Chromium 桌面构建等） | 它来自不同的签名、不同的 build-id、不同的 J/N 表（实测同一版本号的 switch 号都不同，见 STATUS §3.6），属于"跨构建混用 C++ 对象"；制品等级门禁只放行 `exact`（`docs/ARTIFACTS.md` §4） |
| 在解析失败时使用"上次已知可用"的 switch 号/偏移/方法索引 | 这些值随构建变化；猜错的号会派发到另一个原生函数且不抛错。解析失败必须停止 |

---

## 3. 每次调用必须记录的证据

原生方法返回的状态串（分号分隔的 `key=value`）必须包含：

- `ok`：整体是否成功；
- `stage`：停在 `precondition` / `resolve` / `abi` / `vm_call_exception` / `vm_only` / `ok` / `vm_direct_mismatch` 中的哪一个；
- `value`：直接调用得到的值；
- `vm`：VM 中介调用得到的值（若已执行）;
- `fn`：读取到的函数指针（若已读取）；
- `detail`：含指针校验范围与 `vm/direct agree` 与否。

缺任何一项，该次结果不得计入产物。

---

## 4. 与路线的对应

- **路线 A（复用宿主 C++ 组件）**：被 2.1 的实测否决，本规范不为其提供任何调用通道。
- **路线 A2（版本化 JNI 接口移植）**：本规范即其调用规则。范围仅限宿主已经暴露的 JNI 方法。
- **路线 B（独立引擎 + IPC）**：不经过本规范；其安全规则见 `docs/architecture/phase8-extension-runtime.md`（Phase 8 已实现生产形态；本条原文的“本轮按指令不实施”是 Phase 2 当时状态）。
- **方案 D / E**：禁止。

---

## 5. 版本升级时的重新核对清单

每个新宿主版本，在启用 A2 调用前必须重新确认：

1. `J/N`（JNI Zero 代理类）的类名与包名 —— **运行时自动**（`HostInterfaceResolver` 跨 split 查找声明）；
2. 目标方法的 mux 名与描述符（由 Java 签名机械推导，工具 `tools/analysis/host_interface_identify.py`）—— **运行时自动**（描述符不匹配即拒绝）；
3. 若方法带 switch 号，从**该版本自己的 dex** 读出调用点常量，不沿用旧值 —— **运行时自动**（`HostDex.findMuxSwitch`，无固定回退值；解析失败返回 -1 并停止调用）；
4. 该方法的 Java 侧是否有等价公开 API，可作为地面真值比对 —— **首次接入时需要人工确认一次**；
5. 函数指针仍落在宿主可执行映射内 —— **运行时自动**（`HostNativeProbe` 映射区间校验）。

第 3 条是本轮实际踩到的坑：`ZJ` 形态的方法在 158 里有 16 个，switch 号从 122 到 138，只有 `isIncognito` 是 133。沿用旧号或按顺序猜号会调用到别的方法。因而 `HostNativeProbe` 里旧的 `sIncognitoSwitch > 0 ? sIncognitoSwitch : 133` 回退已被**删除**，`tools/analysis/host_interface_identify.py --check` 现在断言它不再出现（见 STATUS §3.6）。
