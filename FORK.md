# 神映（私人分支）

这是基于 [esp32-keymapper](https://github.com/Gzzsfs/esp32-keymapper)（GPL-3.0）的私人分支，保留原有硬件协议、手机串联、固件烧录和更新功能，并把显示名称改成「神映」。

## 和上游的差异

- Windows 窗口标题/顶栏、Android 启动器名称、固件网页标题：改为「神映」。内部注册表键、互斥量、窗口类、APP 包名、USB 识别码、热点前缀和串口协议都没有改。
- 更新地址改为 **GitHub Releases**：`https://github.com/<owner>/<repo>/releases/latest/download/`。
- 更新清单和 APK 改用本分支自己的签名密钥。
- 新增 `.github/workflows/release.yml`，由 GitHub Actions 构建三端并生成发布文件。
- 更新工具 `tools/update_sign.py` 改为纯 Python 的 ECDSA P-256 实现，不再依赖 openssl。
- 2026-12-22 同步上游 Windows 1.3.5 / Android 3.0.9 / 固件 2026122002：本分支版本为 Windows 1.5.3（10503）、Android 3.3.0（61）。保留本分支包名 `com.diy.keymapper`、神映品牌和 GitHub 更新渠道；没有采用上游换包到 `com.hyc.computer` 的 Move/HAY 迁移。Windows 烧录与上游一样一律从 0x0 写入完整固件。

## 第一次发布前

仓库必须是公开仓库，因为应用和手机 App 要在不登录 GitHub 的情况下下载 Release 资产。若是私有仓库，需要另建一个公开的发布仓库（本流程暂未自动处理这种情况）。

> **仓库哈希算法：** 当前使用的 GitHub 仓库是 Git 的 SHA-256 对象格式（GitHub 2026 年公开预览功能）。本地工作树的 Git 仓库也已用 `git init --object-format=sha256` 建立；SHA-1 与 SHA-256 仓库不能互相推送。GitHub-hosted runner 目前的 Git 还不能检出 SHA-256 仓库，所以工作流不使用 `actions/checkout`，而是直接从当前 commit 下载源码 tarball 后再构建。

1. 在 GitHub 创建公开仓库并推送本分支。
2. 在仓库的 `Settings → Secrets and variables → Actions` 添加四个 Repository secret：

   | Secret | 内容 |
   |---|---|
   | `UPDATE_KEY_MAIN_B64` | `.tools/release-key/main.pem` 的 Base64 |
   | `UPDATE_KEY_BACKUP_B64` | `.tools/release-key/backup.pem` 的 Base64 |
   | `ANDROID_KEYSTORE_B64` | `.tools/android/release.keystore` 的 Base64 |
   | `ANDROID_KEYSTORE_PASS` | APK 签名密钥库的密码（明文） |

   这四项的现成值在本地工作区的 `.tools/release-key/github-secrets.txt`（每行 `NAME=值`），不要提交到仓库，也不要发给别人。两把 ECDSA 私钥、APK 密钥库和密码都要另外做好备份；私钥丢失后将无法再发布能通过旧版应用验证的更新，APK 密钥库丢失后手机端也无法覆盖安装更新。

3. 推标签触发构建和发布，或在 Actions 页面手动运行 `Build and release`：

   ```sh
   git tag v1.3.2-personal
   git push origin v1.3.2-personal
   ```

   手动运行时要填写一个 tag（例如 `v1.3.2-personal`）、更新说明，以及是否创建 GitHub Release。

如果习惯用 GitHub CLI，可在登录后一次设置好远端和 Secrets（本地密钥值已拆成单个文件，位于 `.tools/release-key/secret-*.txt`，同样不要提交）：

```sh
git remote add origin https://github.com/<owner>/<repo>.git
git push -u origin main
gh secret set UPDATE_KEY_MAIN_B64 --repo <owner>/<repo> < .tools/release-key/secret-UPDATE_KEY_MAIN_B64.txt
gh secret set UPDATE_KEY_BACKUP_B64 --repo <owner>/<repo> < .tools/release-key/secret-UPDATE_KEY_BACKUP_B64.txt
gh secret set ANDROID_KEYSTORE_B64 --repo <owner>/<repo> < .tools/release-key/secret-ANDROID_KEYSTORE_B64.txt
gh secret set ANDROID_KEYSTORE_PASS --repo <owner>/<repo> < .tools/release-key/secret-ANDROID_KEYSTORE_PASS.txt
```

Workflow 会：

- 用 Zig 0.17.1 构建 Windows 端；
- 用 JDK 17 + Android SDK 34 构建并签名 APK；
- 用 `espressif/idf:v5.5.1` 容器构建 S3-A、S3-B 固件并合并成完整镜像；
- 用 `.tools/release-key/main.pem` 签 `update.signed`，生成固件库 `manifest.json`；
- 创建 GitHub Release，上传 exe、apk、两份固件和两个清单。

## 更新应用/固件

- 每次发新版前先提高版本号：
  - Windows：`windows-app/src/app.h` 的 `APP_VERSION` 和 `APP_BUILD`（`主×10000 + 次×100 + 修`）。
  - Android：`android-app/AndroidManifest.xml` 的 `versionCode`（必须比上一版大）和 `versionName`。
  - 固件：若固件内容变了，先加大 `touch-side/main/version.h` 的 `FW_BUILD`（格式 `YYYYMMDDNN`）。
- 然后推一个新 tag。三端都没有改的组件也会重新构建并出现在清单中，版本号保持不变的应用不会提示更新，但新安装用户会拿到最新版本。
- Windows 程序和 Android App 每次启动/定时检查 `update.signed`；固件库从 Release 的 `manifest.json` 下载。
- 发布后也可以手动编辑 GitHub Release 的说明；更新弹窗里的说明来自 `update.signed`（由标签对应的提交说明产生，或手动运行 Workflow 时的“Release notes”输入）。

## 手机端安装注意

APK 使用本分支自己的密钥签名，和作者发布的正式版签名不同。同一包名下无法直接覆盖安装：

1. 先卸载手机上的官方「键鼠映射」App（键位保存在板子里，仍会保留；手机里的悬浮球/设置等本地数据会丢失，需要重新设置）。
2. 安装本分支的 APK。
3. 以后本分支的新版本可以直接覆盖安装。

如果手机上已经能通过官方 App 更新到新版，不要用官方服务器更新本分支，否则会换回官方版本和官方签名。

## 本地构建

### Windows 端

需要 Zig 0.17.1。在项目根目录：

```sh
mkdir -p .tools/zig
# 把 Zig 0.17.1 解压到 .tools/zig（里面要有 zig 可执行文件）
bash windows-app/build.sh
```

输出 `windows-app/build/keymapper-pc.exe`。构建前先执行 `python3 tools/configure_repo.py owner/repo`，把更新地址写入代码。

### Android

本机环境里应有 `.tools/android/jdk`、`.tools/android/bt/android-14`、`.tools/android/platform/android-34`（或通过环境变量指定）。签名密钥库放在 `.tools/android/release.keystore`，然后：

```sh
KEYSTORE=/absolute/path/to/release.keystore \
KEYSTORE_PASS='你的密钥库密码' \
KEY_ALIAS=key \
bash android-app/build.sh
```

输出 `android-app/build/keymapper.apk`。`KEYSTORE`、`KEYSTORE_PASS`、`KEY_ALIAS` 不设置时会退回上游的 debug 密钥库（仅适合测试）。

### 固件

需要 ESP-IDF 5.5.1：

```sh
idf.py -C input-side set-target esp32s3 build
idf.py -C touch-side set-target esp32s3 build
```

要得到应用里烧录用的完整镜像，在每个项目的 `build/` 目录执行：

```sh
python -m esptool --chip esp32s3 merge_bin -o full.bin @flash_args
```

## 许可

本分支沿用 GPL-3.0。原作者、原始仓库和许可证保留在项目中；对外分发修改版时请按 GPL-3.0 提供对应源码并保留原有版权声明。不要使用原作者的更新私钥或冒用原作者的发布渠道。
