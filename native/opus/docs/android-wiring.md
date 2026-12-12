# Android Shell Integration Notes (reference only)

本页描述以后把本单制品接入 Beamio Android 壳时的推荐落点。本单**不修改** Android 壳或 chat-sdk-android 工作树。

## 制品

- 路径（本任务）：`artifacts/android/<abi>/libbeamio_opus.so`（及同目录 `libopus.a`）
- ABI：`arm64-v8a`、`armeabi-v7a`、`x86_64`
- `minSdk`：24（与壳现网一致）
- 形式：优先使用 **共享库 `.so`**
  - 原因：壳侧可用 `jniLibs` 直接打包；一个 `System.loadLibrary("beamio_opus")` 即可拿到封装符号；静态 `libopus.a` 已链进 `.so`，运行时不必再 load 第二份。
  - 若壳已有 `externalNativeBuild` 想源码同编，可改用 `libopus.a` + `beamio_opus_jni` 源文件，但默认交付以 `.so` 为准。

## 推荐接法（择一）

### A. `jniLibs` 预编译（最快）

1. 把各 ABI 的 `libbeamio_opus.so` 放到例如  
   `app/src/main/jniLibs/<abi>/libbeamio_opus.so`。
2. `build.gradle.kts` / Groovy：
   - `ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }`
   - 无需为本库再开 CMake，除非还有别的 native 代码。
3. Java/Kotlin：`System.loadLibrary("beamio_opus")`，再经 JNI 绑定层调用  
   `beamio_opus_encoder_create` / `encode` / `decode`（含 `decode_fec`）/ `ctl` / `destroy`。  
   本单只提供 **C 符号**；JNI `Java_*` 桩留给接线席按壳包名生成。

### B. `externalNativeBuild` 同仓编译

1. 在壳 module 的 `CMakeLists.txt` 里 `add_subdirectory` 指向锁定的 `opus-1.6.1` 与本仓 `build/jni`，或  
   `IMPORTED` 引用本单产出的 `libopus.a` + 编译 `beamio_opus_jni.c`。
2. `android { defaultConfig { externalNativeBuild { cmake { ... } } } }`，`abiFilters` 同上。
3. 链接时加上 `-Wl,-z,max-page-size=16384`（Android 15 16KB 页）。

## NOTICE / 许可证落点

- 复制本仓 `build/NOTICE` 与上游 `COPYING`（sha256 `01e1167d…`）到壳的第三方许可证目录，建议对齐 chat-sdk-android 的  
  `chat/src/main/assets/.../licenses/` 模式，或壳根 `THIRD_PARTY_NOTICES`。
- 登记三项：tarball sha256、tag commit `22244de5…`、COPYING sha256；许可证名 BSD-3-Clause + 专利声明链接。

## 编码参数（与产品约定对齐，接线时不要改默认）

- VOIP、48 kHz、单声道、默认 20 kbps（16–24 可调）、60 ms 帧、带内 FEC 开、`packetlossperc=10`
- 静音心跳仍用既有 10 字节 BPCM，不改静音条款

## 不要做的事

- 不要在接线前提前改壳协议 / 桥接口
- 不要用 Homebrew 或其他未锁定二进制替换本单制品
- 产品仓测试入口仍走 `run-host-tests-beamio.sh`，不要为接库单独乱调 `./gradlew`（本建链单除外）
