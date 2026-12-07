# 发版

## 步骤

1. 在 `app/build.gradle.kts` 里把 `versionCode` 加 1、`versionName` 改成新版本，提交 `release: bump version to X (versionCode N)`。
2. `./gradlew :app:assembleRelease`。出包后会自动接着跑 `signReleaseApks`，在 `app/build/outputs/apk/release/` 下生成两个签好名的包：
   - `Mika-vX.apk`：全架构包；
   - `Mika-vX-arm64.apk`：只带 arm64-v8a 原生库的小包。
3. 推送 main，打标签 `vX`，用 `gh release create vX --title "Mika vX" --notes-file <更新说明> --latest` 上传这两个包。更新说明沿用之前版本的写法：新功能、优化、修复三类，写用户能感到的变化。

应用内的更新检查读的是 GitHub 最新发布，只接受同一包名、版本更高、签名对得上的附件，详见 `about/ApkUpdater.kt`。

## 签名

### 两把钥匙

- **旧证书**：0.1.54 及以前的版本都是用一台开发机的调试证书签的（`CN=Android Debug`，SHA-256 `11d82266…3fa8`）。
- **发布密钥**：从 0.1.55 起，新包都用发布密钥签（`CN=Mika, O=wangzan101`，SHA-256 `83a8dbc6…27d2`）。

签名用的是 APK 签名 v3 的密钥轮换。仓库里的 `app/signing/mika.lineage` 是换钥证明：用旧证书签名，声明它的继任者是发布密钥。这个文件只包含证书和签名，没有私钥，可以公开。

`signReleaseApks` 签包时，把两个签名者和这份换钥证明一起交给 `apksigner sign`，并设 `--rotation-min-sdk-version 28`。这样装着旧版的手机（minSdk 29，都认 v3）能直接覆盖升级，系统记下的签名历史是「旧证书 → 发布密钥」。

以后的每个版本都要这样签：带着换钥证明，两把钥匙都要用到。

### 本机配置

两把钥匙和密码都不进仓库，只放在发版那台电脑上：

```properties
# ~/.gradle/gradle.properties
mikaReleaseStoreFile=/Users/<you>/.mika-signing/mika-release.p12
mikaReleaseStorePassword=<发布密钥库密码>
mikaReleaseKeyAlias=mika-release
mikaOldStoreFile=/Users/<you>/.mika-signing/mika-old-debug.keystore
```

旧证书的密钥库就是 Android 调试密钥库（密码 `android`，别名 `androiddebugkey`）。这里拷了一份到 `~/.mika-signing/`，不依赖 `~/.android/debug.keystore` 还在。

缺任何一项，`signReleaseApks` 都会跳过，只留下 `*-unsigned.apk`。贡献者和 CI 构建不受影响。

### 备份

`~/.mika-signing/` 下的两个密钥库，加上发布密钥库的密码，必须在别处另存至少两份，比如密码管理器、加密网盘、离线存储。只要丢了其中任何一个，以后的新版本就不能覆盖安装了，用户只能卸载重装，数据也会丢。

### 换到另一台电脑

1. 把两个密钥库拷到新电脑。
2. 按上面的格式写好 `~/.gradle/gradle.properties`。
3. 跑一次 `./gradlew :app:assembleRelease`。
4. 用 `apksigner verify --print-certs` 检查：输出的证书应是发布密钥（`83a8dbc6…`）。

### 验证

- **签名**：`apksigner verify -v --print-certs <包>`，应看到用 v3 校验通过、证书是发布密钥。
- **覆盖升级**：在装着旧版的模拟器上 `adb install -r <包>`，应安装成功，`firstInstallTime` 不变。`dumpsys package com.wangzan101.mika` 的 `past signatures` 里应同时有新旧两个证书。

### 换钥后的一次性影响

手机助手（`HelperProcess`）启动时记下 Mika 的证书指纹。换钥后第一次升级时，还在运行的旧助手会发现指纹对不上，自行退出。这和平常 Mika 更新后的情况一样：Mika 会用新的指纹重新拉起助手；拉不起时，按引导重新启动一次即可。
