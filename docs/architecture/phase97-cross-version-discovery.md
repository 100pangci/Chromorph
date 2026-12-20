# Phase 9.7 跨版本帧发现增量

本页记录本轮对官方 Chrome 157 和 158 分拆 APK 的离线发现结果，以及 Loader 对混淆变化的安全处理。报告文件是
`artifacts/official-chrome-phase97-cross-version-discovery.json`。

## 发现策略

`HostFrameQuery` 先寻找稳定的上游方法名。方法名在某个版本缺失时，按以下结构配对候选。

1. `WebContentsImpl` 的无参数 `RenderFrameHost` 返回方法作为主帧候选集合。
2. `RenderFrameHostImpl` 的同返回类型无参数方法作为主帧自指检查。
3. 帧对象的无参数身份返回方法与 `WebContentsImpl` 的单参数反查方法必须共享同一个参数类型。
4. 帧树方法只接受唯一的 `List` 或数组返回候选。
5. 主帧候选在真实对象上必须同时满足非无痕、主帧自指、Global ID 反查得到同一对象，并且已有真实渲染进程 ID。多个候选通过时返回不可用，不选第一个。

这些条件只交换对象的逻辑 ID 和代次。它们不传递指针或对象地址。身份候选不唯一时，受影响的标签能力保持禁用，其余 Loader 能力继续工作。

## 离线矩阵

| Chrome | 稳定名称 | 形状配对 | WebContents 同形状候选 | 结果 |
| --- | ---: | ---: | ---: | --- |
| 157.0.8103.78 | 否 | 1 | 2 | 需要运行时主帧自指和 ID 反查，不能静态选择 |
| 158.0.8127.107 | 是 | 1 | 2 | 使用稳定名称，并继续执行运行时交叉验证 |

两版均为 `com.android.chrome`、`arm64-v8a`、同一官方签名摘要。Native Build ID 不同，APK 集摘要也不同。157 的 `executeJavaScriptInIsolatedWorld` 稳定入口未在离线 DEX 中出现，因此这份矩阵没有把 157 记录为脚本执行兼容。它只证明帧身份发现的可配对证据，不能替代真机验证。

## 验收边界

离线扫描不会宣称实际渲染进程归属、真实 Origin、权限或页面交互。每个新宿主仍须在设备上完成主帧对象、全局 ID 反查、渲染进程和扩展能力探针，候选歧义必须保持 fail-closed。
