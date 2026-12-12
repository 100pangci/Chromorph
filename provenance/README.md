# 上游来源清单

`upstream-provenance.json` 是机器可读清单，不是说明文档的副本。每个条目对应
一个上游派生组件，记录：

- `upstream`: 仓库、锁定提交、原始路径、git blob id、内容 SHA-256 和修改该
  路径的补丁栈条目；
- `local`: 本仓库中的适配文件或捕获产物及其 SHA-256；
- `derivation`: `linked-upstream`、`adapted-copy`、`adapted-port`、
  `host-adapter` 或 `vendored-build-output`；
- `notes`: 为什么需要适配，以及替换了哪些宿主接缝。

生成与校验：

```bash
python tools/sync/gen_provenance.py
python tools/sync/gen_provenance.py --check
python tools/analysis/architecture_gates.py --strict
```

`--check` 需要 `upstream/chromium/src` 位于 `upstream.lock` 锁定的提交。哈希
从上游 git 对象库读取，不读取已被补丁修改的工作树，因此补丁应用状态不会改变
清单结果。CI 的 `ci.yml` 在无上游检出的新克隆上做结构校验，
`compatibility-matrix.yml` 在 self-hosted 构建机上执行完整 `--check`。

清单由脚本生成，不手工编辑。新增上游派生文件时，在
`tools/sync/gen_provenance.py` 的 `COMPONENTS` 表中登记，再重新生成。
