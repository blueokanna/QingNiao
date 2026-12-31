# GitHub Release 与应用在线更新

发布仓库为 [blueokanna/qingniao](https://github.com/blueokanna/qingniao)。[Android delivery 工作流](../.github/workflows/android-delivery.yml) 构建、验证并上传产物；维护者手动触发后可以创建正式签名的 **Release 草稿**，审核和真机验证完成后再发布。

## 触发方式与版本

| 操作 / 输入 | 结果 |
| --- | --- |
| PR、推送 `main` / `master`，或手动运行且 `production=false`、`release_tag` 留空 | Debug 验证产物；不生成 `update.json`，不创建 Release |
| 手动运行，`production=true`、`release_tag` 留空 | 按所选提交生成三个生产签名 APK 与 `update.json`，仅上传 Actions artifact |
| 手动运行，`production=true`、填写未发布的稳定版标签 | 检出已有标签、核验版本并创建 Release 草稿 |
| 运行 [Publish Android rebuild](../.github/workflows/android-rebuild.yml) | 用已验证的正式构建更新同一版本的 Latest，保留原始标签和历史附件 |
| `release_tag` 非空但 `production=false` | 立即失败，不能用 Debug APK 创建 Release |
| 推送 Git 标签 | 不触发发布；需要维护者手动运行工作流 |

当前 Flutter 版本为 **`0.1.4+1`**，两个 Rust crate 和 Flutter 的本地 Rust 插件均为 **`0.1.4`**。Android 的 `versionName=0.1.4`，`versionCode=4012` 由 [`android/gradle.properties`](../android/gradle.properties) 独立维护。Flutter 的 `+1` 显示在应用更新页。每次正式发版都要增加 Android 版本码，三个 APK 必须一致。`force-version-code-ignoring-abi=true` 关闭 Flutter 的分架构版本偏移。生产任务在编译前对照 Latest 的 `update.json` 检查版本能否升级。

历史 x86_64 分包曾使用 4000 段版本码。0.1.2 的统一包使用 4009，0.1.3 使用 4010，0.1.4 首次发布使用 4011。0.1.4 的三包构建使用 4012。Android 侧以 `longVersionCode` 读取已安装版本，支持 **`1..2100000000`**。

稳定版的 Release 标签为 `v<major>.<minor>.<patch>`。既有客户端按标签精确识别更新。同版本追加构建时保留原始 Git 标签，用单独的源码标签（本次为 `v0.1.4+1`）和 `source-commit.txt` 标明生产 APK 的准确来源。原 `v0.1.4` 源码标签对应 4011。工作流独立检出 `github.workflow_sha` 下的发布工具，记录在 `delivery-tools-commit.txt`。

## GitHub Actions secrets

在仓库 **Settings → Secrets and variables → Actions → Repository secrets** 配置以下五项，使用同一套真实生产签名材料：

| Secret | 内容 / 用途 |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | 生产 JKS / PKCS12 密钥库完整文件的 Base64；构建时解码到 runner 临时目录 |
| `ANDROID_STORE_PASSWORD` | 密钥库密码，映射到 `QINGNIAO_STORE_PASSWORD` |
| `ANDROID_KEY_ALIAS` | 生产签名私钥别名，映射到 `QINGNIAO_KEY_ALIAS` |
| `ANDROID_KEY_PASSWORD` | 私钥密码，映射到 `QINGNIAO_KEY_PASSWORD` |
| `ANDROID_SIGNING_CERT_SHA256` | **生产签名证书**的 SHA-256 指纹，64 位十六进制，也接受冒号分隔和大写；不要填 APK 文件散列或公钥散列 |

密钥库路径由 CI 注入 `QINGNIAO_KEYSTORE_PATH`，无需另外配置 secret。证书指纹是公开标识，使用 secret 是为了集中配置，不能代替私钥保护。可以在可信本机通过 `keytool -list -v -keystore <生产密钥库路径> -alias <生产别名>` 交互输入密码，核对输出的证书 SHA256。不要在日志打印密钥库 Base64 或密码，不要生成临时“生产密钥”来通过校验，也不要把开发机 `debug.keystore` 配成生产密钥。

工作流使用自动提供的 `GITHUB_TOKEN`，只有发布任务申请 `contents: write` 和 `actions: read`，无需个人访问令牌。仓库策略必须允许这些 job 权限。仅从已审核的分支运行生产构建、选择可信标签，因为构建过程会执行标签内的代码。缺少任意 secret、Gradle 缺少签名凭据、签名验证失败或证书指纹不匹配都会失败。临时密钥库在 `always()` 清理步骤删除。

## 发布产物与检查

一次 `--split-per-abi` 构建由 Gradle 同时生成独立安装包和通用包。发布以下三个生产签名 APK，并用 [`tool/generate_release_metadata.py`](../tool/generate_release_metadata.py) 生成同一份 UTF-8 `update.json`。

| 适用系统 | Release 文件 | 原生库 ABI |
| --- | --- | --- |
| ARMv7，32 位 ARM Android | `qingniao-armv7.apk` | `armeabi-v7a` |
| ARMv8，64 位 ARM Android | `qingniao-armv8.apk` | `arm64-v8a` |
| Universal，兼容旧版和 x86_64 | `qingniao-release.apk` | `armeabi-v7a`、`arm64-v8a`、`x86_64` |

元数据的字段契约如下，不另行加入任意 APK 下载 URL：

| 字段 | 类型 / 值 |
| --- | --- |
| `schemaVersion` | 整数 `1` |
| `versionName` | `pubspec.yaml` 的 `+` 前部分，当前为 `"0.1.4"` |
| `versionCode` | Android 安装及升级的版本码，当前为 `4012` |
| `buildNumber` | Flutter 构建号，当前为 `1`，兼容缺少该字段的旧清单 |
| `variants` | `armeabi-v7a`、`arm64-v8a` 两个条目，各含独立的 `apkName`、`sha256` 和 `size` |
| `apkName` | 固定 `"qingniao-release.apk"` |
| `sha256` | 实际附件完整字节的 SHA-256，64 位小写十六进制 |
| `size` | 实际附件大小，正整数字节数，不超过更新器的 256 MiB 下载上限 |

生成器逐包执行 `apkanalyzer manifest print` 和 `apksigner verify --verbose --print-certs`，核对 `com.blue.qingniao`、独立安装能力、版本、APK v2/v3 签名、生产证书、ZIP 重复项和各自的原生库集合，拒绝 debug 或 testOnly 包。每包都有独立的 SHA-256、大小、签名与原生库报告。任一校验失败都不会生成 `update.json`。

工作流同时保留 `SHA256SUMS`、`signature.txt`、`source-commit.txt`、`delivery-tools-commit.txt`、Flutter / Rust 版本和 `native-pages.json`。原生页大小及 ZIP 对齐检查继续执行；这不代替在 16 KB 页大小设备上的运行验证。重新运行创建 Release 时，若同名 Release 已存在，`gh release create` 会失败，不覆盖已发布附件。

## 应用内行为

「设置 → 关于 → 应用更新」显示实际安装版本、可用版本、下载进度和发布说明。自动检查默认开启，启动和恢复前台时按间隔检查，持续前台每 5 分钟复查，检查失败后自动重试间隔为 30 分钟。客户端通过 ETag 向 GitHub 发起条件请求，收到 304 时复用本进程已校验的发布元数据。用户可以关闭自动检查或手动检查。后台停止定时检查和界面进度轮询，下载过程中若系统结束进程，下次从更新页重新下载。

下载使用独立原生线程及 64 KiB 缓冲区，不占用短信处理队列，不把完整 APK 读入 Dart 内存。只接受指定 GitHub 仓库的 Release 附件及明确允许的 HTTPS 资产跳转，校验长度、SHA-256、包名、版本和当前安装包的签名者，并拒绝 debuggable / testOnly 包。安装前再次校验私有缓存文件；损坏或校验失败后可重新下载。下载不会自动安装：需要用户允许本应用安装来源，再点击安装，由 Android 系统安装器确认。

如果下载地址连接失败或返回临时错误，更新器可使用同一个 GitHub Release 中的附件 ID，通过官方 API 重试。GitHub 返回 SHA-256 时，会额外核对清单和对应的 APK 摘要。文件内容或签名校验失败时终止更新。GitHub 不可达、限流或正式 Release 缺少有效附件时会显示检查失败。Latest 接口返回 404 时显示「暂无可用的正式发布版本」。

## 从草稿启用在线更新

1. 提交该版本的全部源码和发布工具，确认目标标签已经推送并指向通过 CI 的提交。工作流不会移动标签。
2. 在 Actions 的 **Android delivery → Run workflow** 选择维护分支，填写尚未创建 Release 的稳定版 `release_tag`，勾选 `production`。
3. 工作流通过后，在 Releases 打开生成的草稿。核对三个 APK、`update.json`、源提交、生产证书指纹和散列。补充变更说明，并在目标设备验证安装、升级和主要功能。
4. 维护者确认后，将草稿发布为**非 prerelease 的正式 Release**，并设为 **Latest**。只有完成这一步才对在线更新可见。
5. 检查 [GitHub latest API](https://api.github.com/repos/blueokanna/qingniao/releases/latest) 返回该 Release，`draft=false`、`prerelease=false` 且 `assets` 包含三个 APK 和更新清单。

### 同版本追加正式构建

1. 保持三段版本名不变，设置新的 Flutter 构建号并增加 Android 版本码。从默认分支运行 **Android delivery**，勾选 `production` 并留空 `release_tag`。下载 `qingniao-android` 验收，记录工作流运行 ID。
2. 为通过验收的源码提交创建并推送 `v<版本名>+<Flutter 构建号>` 标签。保留原 `v<版本名>` 标签，保证旧版客户端可以继续使用稳定版下载地址。
3. 在默认分支手动运行 **Publish Android rebuild**，填写 `production_run`、当前线上 Android 版本码 `previous_code` 和新发布说明 `notes`。此操作会直接更新公开的 Latest。工作流核对构建来源、源码标签、签名及重新生成的清单，并拒绝降级、跨版本替换或修改不可变的 Release。
4. 工作流先上传有临时前缀的文件并核对 GitHub 返回的 SHA-256，再将有变化的原附件重命名为 `archive-<旧版本码>-<文件名>.bak`。未变化的文件原样保留。最后切换 `update.json`，然后验证全部正式文件。GitHub 逐个重命名附件，切换时检查更新可能短暂失败，稍后可重试。
5. 确认公开的三个 APK、`SHA256SUMS` 和 `update.json` 与已验收的产物一致，并从旧正式版检查应用内升级。GitHub 自动生成的源码压缩包仍对应初始标签，最新源码以 `source-commit.txt` 和追加构建的标签为准。

### 客户端兼容性

旧版客户端读取顶层通用包信息。新版以 `Build.SUPPORTED_ABIS` 首选 ABI 匹配 `variants`，没有相应条目时使用通用包。对于已声明的分包，文件名、Release 标签、附件大小、校验值或实际 ABI 不符都会中止更新。下载链接只来自同一正式 Release，安装前再次验证完整性、签名、版本和原生库。用户仍需在系统安装器确认。

同签名与更高版本代码是覆盖升级的前提。更新器要求下载 APK 与当前安装包的 signer 集合完全一致，当前不支持签名轮换或历史签名 lineage。已安装 Debug / Profile 开发签名的应用，不能把正式 APK 当作同签名更新；不要通过清除用户数据或伪装签名解决此问题。生产密钥丢失或更换属于单独的签名迁移任务。

## 本地轻量验证

元数据测试只用合成 ZIP、清单和签名工具输出夹具，覆盖版本、签名、架构、散列和失败路径；不需要正式密钥，不构建 Flutter / Gradle：

```powershell
python -m unittest discover -s tool/tests -p 'test_release_metadata.py' -v
python tool/generate_release_metadata.py version --pubspec pubspec.yaml --tag v0.1.4
```

将三个正式 APK 按上表放入 `build/delivery`，设置真实 `QINGNIAO_SIGNING_CERT_SHA256` 后，可按以下方式验证并生成元数据。

```powershell
python tool/generate_release_metadata.py create `
  --pubspec pubspec.yaml --tag v0.1.4 `
  --apk build/delivery/qingniao-release.apk `
  --armv7 build/delivery/qingniao-armv7.apk `
  --armv8 build/delivery/qingniao-armv8.apk `
  --apkanalyzer "$env:ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer.bat" `
  --apksigner "$env:ANDROID_HOME/build-tools/36.0.0/apksigner.bat" `
  --output build/delivery/update.json
```

本机正式构建可使用 [`tool/build-release.ps1 -SplitAbi`](../tool/build-release.ps1) 与已有生产凭据。`app-release.apk` 是通用包，另两个 Flutter 文件名分别包含 `armeabi-v7a` 和 `arm64-v8a`。避免同时运行会重写插件注册文件的测试与正式构建。

CI 固定 Flutter `3.47.9`（提交 `c197ca5199e9ee5661e865596c9c07294dfab51c`）、Dart `3.13.7`、Rust `1.99.1`、JDK `17`、Android build-tools `36.0.0` 和 NDK `28.2.13676358`。这些是工作流配置值；CI 会核验 SDK 身份和实际版本，本地检查不代表完整远端工作流或生产发布已成功。Flutter SDK 固定 `material_color_utilities 0.13.0`，应用约束与锁文件保持兼容。
