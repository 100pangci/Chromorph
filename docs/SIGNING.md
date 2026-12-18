# 签名与恢复

`release-certificates.json` 已登记两项正式证书 SHA-256。不要把开发证书或测试时生成的临时证书填入。首版策略为 Runtime 与 Loader 共用一把专属持久发行密钥，分别校验、记录证书；不与其他应用或验收构建共用。证书公钥可公开，私钥、口令绝不可提交。

## 首次初始化（由密钥保管人执行一次）

首发密钥已初始化，**不要重新生成**。默认路径 `~/.local/share/chromorph/signing/chromorph-release.p12`，别名 `chromorph-release`。文件权限 0600，父目录 0700。用以下命令在本机交互输入口令，复核 SHA-256：

```sh
keytool -list -v -keystore ~/.local/share/chromorph/signing/chromorph-release.p12 -alias chromorph-release
```

仅限全新身份且两项登记均为空时，在受控机器从仓库根目录运行 `python -m tools.release.init_signing`（KDE 使用 `--gui`）。工具两次隐藏输入，最低 10 位可打印 ASCII，建议使用密码管理器生成更长的随机密码。使用 RSA 4096、PKCS12、12000 天有效期，拒绝覆盖已有密钥。由第二人核对 DER 证书 SHA-256 和两项登记，首发后以先前公开 APK 和离线记录复核，禁止从待验包自动信任新证书。

## 受控注入

专用隔离环境使用 `CHROMORPH_KEYSTORE`（仓库外只读文件路径）、`CHROMORPH_KEY_ALIAS`、`CHROMORPH_KEYSTORE_PASSWORD`，可选 `CHROMORPH_KEY_PASSWORD`（缺省同库口令）。由密钥管理器或受保护的环境注入，不在聊天中提供。禁止 `set -x`、环境转储、上传工作区或包含密钥的缓存。只在人工批准且受保护的提交上使用；不能与 PR、上游同步、普通构建共用可持久写入的用户或检出。签名任务结束销毁临时挂载与进程。未配置可信环境前不要把密钥放入 Actions。

`python tools/build/signing.py --check-production` 校验证书及凭据，不能替代登记核对。普通 `--release` 只决定产品代码裁剪，**仍是开发签名**。基础脚本可单独使用 `--production-signing`，不能替代[完整候选构建](RELEASE.md)。完整入口先移除子进程可继承的签名变量，构建后重签独立副本，从最终 Runtime 重新提取 pin，构建 Loader，再重签并检查配对。绝不要重签已配对目录中的单一 APK。

```sh
sha256sum -c SHA256SUMS
for apk in ChromorphExtensionRuntime-arm64.apk Chromorph-LSPosed-arm64.apk; do
  apksigner verify --verbose --print-certs "$apk" || exit 1
  zipalign -c -P 16 4 "$apk" || exit 1
done
```

在候选目录执行，分别核对两项指纹。摘要只能发现内容变化，不能代替受信任证书或来源证明。证书不一致时不要尝试绕过 Android 签名校验；旧研究构建应先备份再卸载，详见[安装指南](INSTALLATION.md)。

## 备份、恢复和事故

保留两份独立加密离线备份，异地保存；口令与介质分开保管，登记访问和交接。定期在隔离设备恢复副本、核对证书、签名一次性测试 APK 并验签，不触碰生产包。丢失、泄露或怀疑泄露时冻结发行、禁用自动凭据、核对历史制品，走私密安全报告流程。不能仅替换指纹继续升级。轮换需另行评估 APK Signature Scheme v3/v3.1 签名谱系、各 Android 版本的覆盖安装、双 APK 交叉版本及 Loader 当前签名检查；在完整真机验证和审核之前，本工具不支持自动轮换。无法续签时明确告知数据迁移和重新安装成本。
