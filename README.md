# Pop 连点器

一个离线运行的 Android 自动手势工具，包含连续点击、顺序点击和滑动动作。

## 功能

- 单点连续点击：添加一个点击步骤，设置循环次数；循环次数为 0 时持续运行。
- 顺序点击：按动作列表从上到下依次执行，可添加最多 50 个点击/滑动步骤。
- 滑动：配置起点、终点和手势持续时间。
- 执行间隔：配置每个动作完成后的等待时间，最小 60 ms。
- 悬浮控制球：授权悬浮窗后，可在其他应用上拖动控制球，并点击开始/停止。
- 本地保存：步骤和运行参数保存在应用本地，不上传服务器。

## 安装与授权

1. 安装 APK 后打开 Pop 连点器。
2. 点击“开启无障碍服务”，在系统设置中找到 Pop 连点器并开启。
3. 点击“开启悬浮窗权限”，允许显示在其他应用上层。
4. 添加点击或滑动步骤，设置间隔与循环次数，然后开始运行。

坐标使用屏幕像素，屏幕左上角为原点。点击动作只使用起点坐标；滑动动作会从起点滑到终点。需要停止时，点击悬浮控制球或回到应用点击“立即停止”。

## GitHub Actions 打包与长期签名

主分支推送和手动运行工作流时，默认只构建一个 **Release APK**，并且必须使用同一把长期签名密钥。若签名密钥缺失、格式错误、密码错误或别名不匹配，工作流会直接失败，不会悄悄生成未签名 APK。

Pull Request 工作流只构建 Debug APK 用于编译检查，不读取 Release 签名 Secrets。

在仓库 **Settings → Secrets and variables → Actions → New repository secret** 中配置以下 4 项：

| Secret 名称 | 内容 |
| --- | --- |
| KEYSTORE_BASE64 | 原始 pop-release.jks 文件的 Base64 文本 |
| KEYSTORE_PASSWORD | 密钥库密码 |
| KEY_ALIAS | `pop-release` |
| KEY_PASSWORD | 密钥密码 |

Windows PowerShell 可用以下命令生成 Base64 文本：

~~~powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("pop-release.jks"))
~~~

配置后，推送到 main 或在 Actions 中手动运行 **Android APK** 工作流，下载唯一的 `Pop-Autoclicker.apk`。不要把 JKS、密码或 key.properties 提交到 Git 仓库，也不要重新生成一把密钥替换它。

## 后续升级

- 保持 applicationId = `com.example.autoclicker` 不变。
- 永久保留同一份 `pop-release.jks` 及其密码和别名；后续每个版本都必须使用这把密钥签名。
- 丢失或更换签名密钥后，已安装版本将无法通过普通 APK 覆盖升级。
- 每次发布升级时，在 `app/build.gradle.kts` 中递增 `versionCode`，并更新 `versionName`。
- 修改代码并推送到 main，GitHub Actions 会自动打包签名版 APK。

## 64 位说明

应用本身使用 Kotlin/Java 实现，不包含 JNI/NDK 原生库；APK 面向 Android 7.0 及以上设备。构建脚本将未来可能加入的原生 ABI 限定为 arm64-v8a，可在 64 位 ARM Android 设备上安装运行。

## 隐私与权限

应用不申请网络权限，不读取屏幕内容。无障碍服务仅声明手势执行能力，用来按用户配置的坐标派发点击和滑动。请只在你有权操作的应用和页面中使用。
