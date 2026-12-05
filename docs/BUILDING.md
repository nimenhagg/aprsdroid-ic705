# 构建与验证

以下命令从仓库根目录运行。构建 Linux 原生库可使用 Linux 或 WSL，并在同一环境安装 Linux 版 Android SDK 和 NDK。Gradle 使用仓库自带 Wrapper。

| 工具 | 当前源码要求 |
| --- | --- |
| Java | JDK 17 |
| Android | SDK 37.2（`platforms;android-37.2`）、Build Tools 37.0.0 |
| Android 构建插件 | Gradle 9.8.1、AGP 9.4.1、Kotlin / Compose Compiler 2.5.0 |
| 原生交叉编译 | Android NDK r30（`30.0.16248370`）、Rust 1.100.1、`protoc`、Python 3 |
| Hamlib 构建 | Autotools、Make、`pkg-config`、`patchelf` |
| 发布用 MapLibre 构建 | CMake、Ninja、Git |

设置 `ANDROID_HOME` 指向 Android SDK。Rust 版本由 [rust-toolchain.toml](../rust-toolchain.toml) 固定，Gradle 发行包及校验和见 [Wrapper 配置](../gradle/wrapper/gradle-wrapper.properties)。SDK 37.2 是编译平台，应用最低 API 为 28，目标 API 为 37。

## 本地 APK

先构建与目标 APK ABI 一致的 Graywolf、Hamlib 和 Hamlib JNI。ARM64 调试包示例：

```bash
abi=arm64-v8a
bash .github/scripts/build_graywolf_android.sh "$abi"
bash .github/scripts/build_hamlib_android.sh "$abi"
bash .github/scripts/build_hamlib_jni_android.sh "$abi"
./gradlew assembleArm64OpenglDebug --no-daemon
```

APK 位于 `build/outputs/apk/arm64Opengl/debug/`。Debug 应用 ID 带 `.debug`。原生库生成到 `build/generated/rustJniLibs/` 和 `build/generated/hamlibJniLibs/`。本地 APK 默认使用 Maven AAR 中的 MapLibre。

| Gradle flavor | ABI | MapLibre AAR |
| --- | --- | --- |
| `arm64Opengl` | `arm64-v8a` | OpenGL |
| `arm32Opengl` | `armeabi-v7a` | OpenGL |
| `arm64Vulkan` | `arm64-v8a` | Vulkan |
| `x86Multi` | `x86` | Vulkan + OpenGL |
| `x8664Multi` | `x86_64` | Vulkan + OpenGL |

## 回归检查

```bash
bash .github/scripts/test_graywolf_loopback.sh
./gradlew verifyReleaseVersion testArm64OpenglDebugUnitTest lintArm64OpenglDebug --no-daemon --stacktrace
```

验证 ARM Release 时，先为 `arm64-v8a` 和 `armeabi-v7a` 各运行上述三个原生构建脚本，再执行：

```bash
./gradlew assembleArm64OpenglRelease assembleArm32OpenglRelease --no-daemon --stacktrace
```

- 本地 AFSK 变更需核对 8、11.025、12 kHz 回环、JNI 导出、ELF 对齐和 APK 中的库哈希。
- 针对连接、恢复、音频或 PTT 的变更，还需用对应电台验证真实 RF、断线恢复和 PTT OFF。涉及导航或动画时在 Android 真机复查。

## 发布构建

发布流程从同版本 MapLibre 源码构建 OpenGL `MinSizeRel` 库，并替换每个 Release APK 对应 ABI 的 AAR 原生库。流程执行 16 KiB ZIP 对齐、签名、单 ABI 检查及内嵌原生库 SHA-256 校验。x86 和 x86_64 的正式发布资产沿用 `-opengl.apk` 后缀。[Release workflow](../.github/workflows/release.yml)

正式 Release 使用 `Mod-v<major.minor.patch>` 标签。更新版本时同步 `build.gradle`、`CHANGELOG.md`、`README.md`、`AGENT.md` 和项目网站中引用的版本及下载资产。发布资产以实际发布页为准。[GitHub Releases](https://github.com/nimenhagg/aprsdroid-ic705/releases)

对应原生依赖源码归档由 Graywolf 和 Hamlib 专项 CI 生成。[Graywolf 源码打包](../.github/scripts/package_graywolf_source.sh) · [Hamlib 源码打包](../.github/scripts/package_hamlib_source.sh)
