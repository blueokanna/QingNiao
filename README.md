<p align="center">
  <img src="android/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="112" height="112" alt="青鸟应用图标">
</p>

<h1 align="center">青鸟 · Qingniao</h1>

<p align="center">青鸟衔星至，尺素寄心间</p>
<p align="center">本地优先的 Android 短信与彩信客户端</p>
<p align="center"><strong>简体中文</strong> · <a href="README_EN.md">English</a></p>

青鸟使用 Flutter 构建 Material 3 Expressive 界面，通过 Kotlin 接入 Android 通信能力，以 Rust 实现消息分析、搜索、星空参数生成与密码学模块。短信管理和验证码识别在本机完成；自建同步与网络推送均为可选功能，默认关闭。

| 项目 | 说明 |
| --- | --- |
| 支持平台 | Android 12 及以上（API 31+） |
| 应用包名 | `com.blue.qingniao` |
| 当前源码版本 | Flutter **0.1.4+1** · Rust **0.1.4** · Android versionCode **4012** |
| 技术栈 | Flutter / Dart · Kotlin · Rust |
| 设计 | Material 3 组件、Expressive 形状与 Aurora 动效 |
| 许可证 | [PolyForm Small Business License 1.0.0](LICENSE) |

**导航：** [界面预览](#界面预览) · [功能](#功能) · [设计与渲染](#设计与渲染) · [开始使用](#开始使用) · [开发与构建](#开发与构建) · [可选联网功能](#可选联网功能) · [安全与兼容性](#安全与兼容性)

## 界面预览

<p align="center">
  <img src="docs/images/preview-light.png" alt="青鸟短信浅色界面：收件箱、会话与验证码">
</p>

<p align="center">
  <img src="docs/images/preview-dark.png" alt="青鸟深色收件箱、会话与设置">
</p>

<p align="center">
  <img src="docs/images/preview-navigation.png" alt="青鸟导航栏的边缘高光开关、模糊强度与表面不透明度">
</p>

<p align="center"><sub>界面由 <code>test/preview_screens_test.dart</code> 用真实组件离屏渲染，<code>tool/compose_previews.py</code> 排版。会话和 SIM 信息均使用测试数据。</sub></p>

Android 12 及以上由系统显示适配明暗主题的青鸟启动动画。[桌面图标](assets/branding/qingniao_bird.svg) 使用青碧底色。状态栏小图标使用系统着色的青鸟剪影，提供 [SVG](assets/branding/qingniao_notification.svg) 和 [透明底 PNG](assets/branding/qingniao_notification_512.png)。展开短信通知时，部分系统会显示彩色桌面图标。收件、默认短信角色和内存实测见 [可靠性与性能说明](docs/reliability-and-performance.md)。正式 APK 以 [GitHub Releases](https://github.com/blueokanna/qingniao/releases) 为准。

<details>
<summary>重新生成预览图（PowerShell）</summary>

从仓库根目录运行。Python 环境需要安装 Pillow。

```powershell
$env:QINGNIAO_RENDER_PREVIEW = '1'
flutter test test/preview_screens_test.dart
Remove-Item Env:QINGNIAO_RENDER_PREVIEW
python tool/compose_previews.py
```

</details>

## 功能

| 模块 | 能力 |
| --- | --- |
| 短信与彩信 | 默认短信角色、双卡/eSIM 来源标识、持久化收件恢复、长短信分段、发送与送达状态、混合 SMS/MMS 会话、群组收件人与附件预览 |
| 会话管理 | 搜索、分页、草稿、多选、置顶、归档、黑名单与可配置滑动操作 |
| 未读管理 | 长按底部「消息」将所有消息标为已读；长按「验证码」仅处理验证码会话；验证码导航角标显示未读数量 |
| 验证码 | 本机提取、一键复制、敏感剪贴板标记，可按需开启阅后回收 |
| 回收站 | 恢复、永久删除与保留期限；无法确认系统删除时保留本地记录 |
| 定时发送 | 持久化任务、系统闹钟、启动及重启恢复；缺少精确闹钟权限时使用降级调度 |
| 通知 | 快捷回复、标为已读、复制验证码；增强通知的最终展示由系统决定 |
| 个性化 | 系统动态取色、六套参考色、深浅主题、AMOLED、导航模糊与高光开关、三种自适应图标与字体选择 |
| 语言与无障碍 | 十种语言资源、RTL、系统字体缩放与减少动态效果支持 |
| 在线更新 | GitHub 正式 Release、前台自动检查、下载进度、包名与签名校验、系统确认安装 |

验证码默认保留。开启阅后回收后，只有加载时未读且在前台会话中完整显示约两秒的验证码会移入回收站。滚动、切到后台或进入多选会打断计时。批量已读不触发回收。错过发送时间的定时任务保留待确认，不会在重启后集中补发。

## 设计与渲染

### Material 3 Expressive

收件箱、会话、验证码与设置共用 Material 3 主题和 Expressive 形状。头像在已读状态改变时过渡，静止时停止更新。窗口宽度达到 840 dp 时，底部导航切换为侧边导航。系统动态取色使用 Android 色阶，在 HCT 色彩空间将彩度调整为原值的 80%，尽量保留色相与明度。手动参考色板保持原色。

底部胶囊使用裁剪范围内的实时高斯背景模糊，直接参与当前画面的合成，不使用背景截图。在「外观 → 导航栏外观」中可设置模糊强度 **0–32**、表面不透明度 **55%–95%**；拖动时预览，松手后保存，强度为 0 时关闭模糊。边缘高光开关控制胶囊轮廓的细白光带，默认开启，并随深浅主题调节亮度；关闭后保留基础轮廓。高对比度模式提高表面遮罩浓度。

### Rust 与 GPU 星空

Rust 根据持久化的安装随机种子生成 **32 × 32 RGBA 参数图**，原始数据为 **4 KiB**，描述星点的位置、远近、亮度、色温与变化尺度。参数图与着色器共享复用，不逐帧调用 Rust。

Flutter `FragmentProgram` 在 GPU 上合成背景与星点。亮度以 64–160 秒、漂移以 240–600 秒为基础时间尺度连续演变，单轴位移不超过 1.2 个逻辑像素，形成细微、缓慢且各不相同的变化。Android 启用 Impeller，由引擎选择设备可用的 GPU 后端；资源加载失败时保留静态 Canvas 回退。

星空每秒最多更新 30 次，交互弹簧跟随显示 VSync。省电或减少动态效果时冻结当前星空。AMOLED 模式保留纯黑底与低亮度星点。应用进入后台或收到内存压力通知时会释放搜索索引、形状缓存和可回收的图片。搜索按页读取短信与彩信主题，清空搜索词后也会释放索引。

这些是实现机制，并非功耗或帧率的测量结论。性能评估应使用目标设备上的 profile 构建。

## 开始使用

1. 从 [GitHub Releases](https://github.com/blueokanna/QingNiao/releases/latest) 下载正式包。64 位 ARM 系统选 [ARMv8](https://github.com/blueokanna/QingNiao/releases/latest/download/qingniao-armv8.apk)，32 位 ARM 系统选 [ARMv7](https://github.com/blueokanna/QingNiao/releases/latest/download/qingniao-armv7.apk)，x86_64 或不确定架构时选 [Universal](https://github.com/blueokanna/QingNiao/releases/latest/download/qingniao-release.apk)。应用内更新会按系统支持的架构选包。升级需要相同签名和更高的 Android 版本码。
2. 打开青鸟，点「设为默认短信应用」，在 Android 弹窗中选择青鸟并确认。若系统没有弹窗，点「打开系统默认应用设置」，进入「短信应用」选择青鸟。按需授予短信、联系人及通知权限。
3. 在设置中选择 SIM、通知和外观偏好；仅在需要跨设备同步时配置联网功能。

青鸟取得默认短信角色后，Android 可在界面关闭或进程被系统回收时启动原生接收器。接收器将短信保存到系统收件箱，再按系统通知权限、通知渠道和应用偏好发出提醒。默认角色收到 `SMS_RECEIVED` 时也会进入同一套入库与去重流程。若在系统设置中强行停止应用，需要重新打开青鸟以恢复接收。重启后的普通短信以设备首次解锁后的系统投递为准。 [短信投递与验收](docs/reliability-and-performance.md)

「设置 → 设备与权限诊断」显示当前默认短信应用、短信组件注册情况和窗口硬件加速状态。「短信如何唤醒青鸟」列出最近的接收时间、写入系统收件箱的时间和通知提交结果。若有待写入的短信，恢复默认角色和权限后可以点「重试」。测试通知只验证通知渠道，不能验证运营商投递。

在 OnePlus、OPPO 或 realme 上，如果清理后台后收不到短信，请在系统的应用管理中找到青鸟，检查自动启动、允许后台活动和通知设置。不同系统版本菜单可能不同。厂商限制直接跳转时，青鸟会打开应用信息页。若系统把应用标记为已停止，需重新打开一次。应用只能补写已经收到并暂存的短信。

青鸟使用 Android 的默认短信角色和应用沙箱，在已 root 的设备上也走相同流程。从最近任务划掉青鸟后，系统仍可唤醒原生接收器。若系统将该操作视为强行停止，需要重新打开青鸟后再接收。

## 工程结构

NextJson 读写设备身份、回收站和同步 API 的 JSON，并保留现有字段名和文件格式。RustBinary 用于 Rust 引擎的本地设置。升级后首次保存设置时，旧 `settings.json` 中的值会一并写入带版本号的 `settings.bin`。原 JSON 保留用于回退，后续设置更新写入二进制文件。

| 路径 | 职责 |
| --- | --- |
| [`lib/aurora`](lib/aurora) | 主题、公共组件、弹簧、形状与环境动效调度 |
| [`lib/messaging`](lib/messaging) | 会话、验证码、编辑器、彩信与回收站 |
| [`lib/updates`](lib/updates) | 更新检查调度、下载状态与安装入口 |
| [`lib/settings`](lib/settings)、[`lib/sync`](lib/sync) | 设置与同步客户端 |
| [`android/app/src/main/kotlin`](android/app/src/main/kotlin) | 默认角色、Telephony、双卡、通知、权限与任务调度 |
| [`rust/src`](rust/src) | 消息分析、搜索、MMS 编解码、星空参数与密码学模块 |
| [`shaders`](shaders) | GPU 星空着色器 |
| [`server-rs`](server-rs) | 可选的自建同步服务 |
| [`test`](test)、[`integration_test`](integration_test)、[`tool`](tool) | 回归测试、设备测试与构建校验工具 |

系统 SMS/MMS Provider 保存运营商消息；应用存储保存归档、回收站和调度等状态。Android 是唯一维护的应用目标，桌面构建文件用于工具链及宿主机测试，不代表提供桌面客户端。

## 开发与构建

### 环境准备

仓库 [CI 工作流](.github/workflows/android-delivery.yml) 固定 Flutter **3.47.9**、Dart **3.13.7**、Rust **1.99.1** 与 JDK **17**；Android 编译 SDK 为 **36**，CI 安装 NDK **28.2.13676358**，本地 Gradle 使用 Flutter 提供的 NDK 版本。`flutter_rust_bridge` 与代码生成器版本均为 **2.13.0**。校验脚本还需要 Python 3。

安装对应工具链、Android SDK/NDK 并接受 SDK 许可；确保 `flutter`、`dart`、`cargo`、`rustup` 与 `python` 可用。以下命令从仓库根目录执行，使用 PowerShell 语法；其他系统可将 `python` 替换为 `python3`。

```powershell
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
flutter doctor -v
flutter pub get --enforce-lockfile
flutter build apk --debug
```

Debug APK 位于 `build/app/outputs/flutter-apk/app-debug.apk`。性能分析使用 `flutter build apk --profile`，输出为同目录的 `app-profile.apk`；两者均不是正式发布签名。

依赖以仓库锁文件为准。CI 使用固定 Flutter 提交及完整标签历史，通过 [`tool/check_flutter_sdk.py`](tool/check_flutter_sdk.py) 校验 SDK 身份；若出现 `0.0.0-unknown`，应修复 SDK 检出状态与标签，而不是伪造版本或删除依赖约束。

### 检查与测试

```powershell
flutter analyze
flutter test
dart run tool/check_localization.dart
python tool/generate_android_strings.py --check
python tool/check_sms_contract.py
python -m unittest discover -s tool/tests -p 'test_*.py'
cargo test --locked --manifest-path rust/Cargo.toml
cargo test --locked --manifest-path server-rs/Cargo.toml
```

Android 单元测试与 lint 在 `android` 目录执行 `./gradlew testDebugUnitTest lintDebug`；Windows 使用 `gradlew.bat`。APK 原生库对齐检查：

```powershell
python tool/verify_android_pages.py build/app/outputs/flutter-apk/app-debug.apk
```

对齐检查不代替 16 KB 页大小设备上的运行验证。新增更新、SIM 与导航设置文案已补齐十种语言，资源检查覆盖键名与占位符一致性；实际语言体验仍需结合设备布局验收。

修改 Rust 桥接接口后，使用仓库的 Android 生成入口更新绑定：

```powershell
cargo install flutter_rust_bridge_codegen --version 2.13.0 --locked
dart run tool/generate_android_bridge.dart
```

### 真机性能测试

```powershell
$env:ORG_GRADLE_PROJECT_qingniaoBenchmark = 'true'
try {
    flutter drive --profile --driver=test_driver/interface_cadence_driver.dart --target=integration_test/interface_cadence_test.dart -d DEVICE_ID
} finally {
    Remove-Item Env:ORG_GRADLE_PROJECT_qingniaoBenchmark
}
```

将 `DEVICE_ID` 替换为 `flutter devices` 中的设备标识。测试使用独立包名 `com.blue.qingniao.benchmark` 和固定测试数据，不申请短信权限；报告写入 `build/verification/device-interface-cadence.json`。它会覆盖默认 profile 输出，交付普通应用前需重新构建。

### 正式签名与发布

将密钥保存在仓库之外，通过受控环境注入以下变量：

| 环境变量 | 用途 |
| --- | --- |
| `QINGNIAO_KEYSTORE_PATH` | 发布密钥库路径 |
| `QINGNIAO_STORE_PASSWORD` | 密钥库密码 |
| `QINGNIAO_KEY_ALIAS` | 签名密钥别名 |
| `QINGNIAO_KEY_PASSWORD` | 签名密钥密码 |

Windows 发布入口会检查凭据、处理残留插件注册文件并输出产物散列：

```powershell
powershell -File tool/build-release.ps1
# 按架构拆分 APK
powershell -File tool/build-release.ps1 -SplitAbi
# 生成 Android App Bundle
powershell -File tool/build-release.ps1 -Bundle
```

手动运行 Android delivery 工作流可生成生产签名的 ARMv7、ARMv8、Universal 三个 APK 和 `update.json`，并创建 Release 草稿。为同一版本追加构建时，可通过 Publish Android rebuild 工作流更新已发布的附件。发布为 Latest 后，应用在启动、恢复前台及持续前台使用期间检查更新。常规检查间隔为 5 分钟，检查失败后自动重试间隔为 30 分钟。用户可在设置中立即检查、关闭自动检查，或下载更新并交由 Android 确认安装。签名配置及发布步骤见 [发布与在线更新](docs/releases.md)。

## 可选联网功能

### 自建同步

```powershell
cargo build --release --locked --manifest-path server-rs/Cargo.toml
```

启动生成的服务程序时传入 `--bind 127.0.0.1:8787 --data /path/to/data.json`，将数据路径替换为实际位置，并在前方配置 HTTPS 反向代理及注册访问限制。接口与客户端实现见 [服务端源码](server-rs/src/main.rs) 和 [同步引擎](lib/sync/sync_engine.dart)。设备令牌属于访问凭据，不应写入日志或公开配置。

同步在前台启动、恢复和周期检查时执行，当前不包含 MMS 附件。部署前请阅读下方的安全边界。

### Firebase 网络推送

网络推送用于通知客户端有同步更新，不代替运营商短信传输，需要自行配置真实 Firebase 项目。

1. 在 Firebase 项目中注册 Android 应用 `com.blue.qingniao`，取得 `google-services.json`。
2. 在「设置 → 网络推送」导入配置，核对后保存；也可手动填写项目 ID、项目编号、Android 应用 ID 与公开 API 密钥。导入文件须匹配应用包名，上限为 128 KiB，不接受服务账号私钥。
3. 设备具备 Google Play services 且可连接 Firebase 后，启用推送、配对同步并复制 FID 推送标识。切换已初始化的 Firebase 项目时，先关闭推送，保存新配置，再从系统应用信息强行停止并重新打开青鸟。
4. 在可信发送端安装 `google-auth`、`requests`，配置具有 FCM 发送权限的 Application Default Credentials，再使用 [`tool/send_sync_push.py`](tool/send_sync_push.py)：

   ```powershell
   python tool/send_sync_push.py --project PROJECT_ID --space-id SPACE_ID --installation-id-file PRIVATE_FILE
   ```

上述参数分别替换为实际项目 ID、同步空间 ID，以及保存 FID 的私有文件路径。发布者也可通过 `python tool/configure_firebase.py android/app/google-services.json` 生成内置配置后重新构建。

推送仅携带 `type=sync_available` 和匹配的 `spaceId`，不携带短信正文。前台收到后触发同步；后台显示通用通知，打开应用后同步。服务端不自动登记 FID，标识变化后需更新。保存配置只验证格式，SDK 注册成功后才保存启用状态；实际投递仍须在自己的 Firebase 项目中验证。

## 安全与兼容性

- **运营商通信：** 普通 SMS/MMS 不具有端到端加密。双卡、MMS、送达回执、后台限制和定时发送均需按设备、ROM 与运营商验证。
- **同步加密：** v1 信封使用 X25519、HKDF-SHA256 与 AES-256-GCM；服务器仍可见设备、公钥、路由、密文大小及时间。当前缺少独立发送者认证，私钥尚未由 Android Keystore 包装，公钥信任绑定仍需验收，不能视为已经安全审计的通信协议。
- **功能边界：** Rust P2P 模块提供 Noise 会话层，但尚未接入设备发现、Wi-Fi Direct 或用户可用的发送流程；RCS 未接入。
- **配置保护：** Firebase 配置存于应用私有目录，应用备份关闭；服务端私钥不得导入客户端或提交仓库。
- **验证范围：** 自动化检查、真机运行与安全审计是不同层次的验证。局部设备结果不代表全机型兼容，固定依赖也不等于逐字节可复现构建。

反馈问题时，请附应用版本、Android/ROM 版本、设备型号、复现步骤及脱敏日志；涉及界面问题可附截图。请移除短信正文、电话号码、验证码、令牌和签名凭据。

## 资源与许可证

字体支持系统字体、HarmonyOS Sans 与 Google Sans，中文使用 HarmonyOS Sans 回退。来源和散列见 [字体清单](assets/fonts/manifest.json)，第三方许可见 [assets/licenses](assets/licenses)。十种语言资源位于 [assets/l10n](assets/l10n)。

六套参考色的来源及转换记录见 [色板清单](assets/palettes/coated_reference.json)；屏幕 RGB 色彩不代表经认证的实体 Pantone 专色匹配。

本项目采用 [PolyForm Small Business License 1.0.0](LICENSE)。使用与再分发应遵守该许可证；字体及第三方依赖保留各自的许可条款。
