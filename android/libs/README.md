# android/libs：随 APK 分发的第三方二进制

本项目原则上不引入第三方库（包括 AndroidX，构建不使用 Gradle/Maven 解析，见 `tools/build-apk.ps1` 文件头）。这个目录放的是唯一例外：**ZXing core 3.5.3**，只负责把相机帧或图片解码成二维码字符串。

| 文件 | 是什么 |
| --- | --- |
| `zxing-core-3.5.3.jar` | Maven Central 的上游原包，未裁剪、未改字节 |
| `LICENSE-APACHE-2.0.txt` | Apache-2.0 许可证全文。jar 内只有 `META-INF/MANIFEST.MF` 与 pom、没有许可证文件；Apache-2.0 第 4 条要求随分发附带，所以在这里单独放一份 |

## 来源与校验

| 项 | 值 |
| --- | --- |
| 上游文件 | `https://repo1.maven.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar` |
| 大小与内容 | 607,650 字节（593.4 KB），332 个条目 / 291 个 class |
| SHA-256 | `8D8064C1636FDAEF7189DD9055C7D59950A8940A12F2293956446EC3C109FD82` |
| 许可证 | Apache-2.0；jar 的 manifest 中标有 `Bundle-License: "The Apache Software License, Version 2.0"` |
| class 版本 | 全部 major 52（Java 8），与本项目 `-source 8` 兼容 |
| 桌面 API 引用 | 0 处，不引用 `java/awt`、`javax/imageio`、`javax/swing`、`sun/`、`javax/xml`、`java/time` |
| 版本说明 | ZXing core 3.5.3（2023-11 发布），纯 Java，无传递依赖 |

重新下载后先核对 SHA-256：

```powershell
(Get-FileHash -Algorithm SHA256 -LiteralPath android\libs\zxing-core-3.5.3.jar).Hash
# 必须是 8D8064C1636FDAEF7189DD9055C7D59950A8940A12F2293956446EC3C109FD82
```

## 为什么是 plain jar，不是 AAR

AAR 需要 Gradle/AGP 做资源合并和 manifest 合并，而本项目的构建链是手工的（aapt2 → javac → d8 → jar → zipalign → apksigner，零 Gradle）。ZXing 的 `core` 制品正好是**只含 class 的 plain jar**：没有资源、没有 AndroidManifest、没有传递依赖，只需要在 `tools/build-apk.ps1` 的两处带上它——`javac` 的 `-classpath` 和 `d8` 的 program 输入。

ZXing 的 `android-embedded` 才是 AAR；这个目录**不要**换成它。

## 构建链怎么用它

```powershell
pnpm --config.shell-emulator=true build   # 构建前端产物
.\tools\build-apk.ps1                     # javac 的 classpath 与 d8 的输入都会自动带上本目录的 *.jar
.\tools\verify-apk.ps1
```

ZXing 接入阶段的体积对照（本机实测）：

| 输入 | classes.dex | APK 内压缩后 |
| --- | --- | --- |
| 不加 jar（只有原壳层代码） | 42.1 KB | 20.9 KB |
| 加完整 jar，但还没有代码调用它（只用于体积对照） | 567.7 KB | 285.1 KB |
| 加完整 jar + 扫码调用代码（接入 ZXing 后的扫码版本） | 589.6 KB | 294.6 KB |

实际调用这个 jar 的是 `android/java/ds/app/QrDecode.java`（解码，不依赖 `android.*`）与 `ScanActivity.java`（Camera2 取帧、从图片选择二维码）。后来加入的手机主机代码还会让整体 dex 更大，上表比较的是 ZXing 本身带来的体积。

解码部分可以脱离真机验证：`tools\qr-decode-check.ps1` 把同一份 `QrDecode.java` 编译到桌面 JVM，运行 `tools/qr-samples/` 中的固定样本（见该目录的 README）。

**jar 本身不会打进 APK 运行，只有 `classes.dex` 会被加载。** 因此 `d8` 必须把 jar 一起转成 dex，否则运行时会报 `NoClassDefFoundError: com.google.zxing...`。

## 是否裁成只含 QR 解码的子集

当前**没有**裁剪：APK 使用完整的 ZXing jar。完整包把 DataMatrix、PDF417、Aztec 等其它码制以及 writer 也编译了进去。若以后为减小体积只保留 QR 扫描，可将 jar 裁到 `com/google/zxing/*.class`、`qrcode/**` 与 `common/**`（约 94 个 class、158 KB，dex 约 161 KB），但必须同时补上：

- 可复现的裁剪生成脚本；
- 上游文件 SHA-256 校验，说明裁剪后的闭包来自哪个原包；
- 在桌面 JVM 上用解码探针复验裁剪后的闭包，确认能完整解出配对串。

缺少这些步骤，后来的人无法确认 jar 的来源，也容易漏掉运行时需要的类。当前保留完整 jar，裁剪留到确有体积需求时再做。

## 分发时如何附带许可证

- 分发 APK（应用市场、网盘或直接发文件）时，必须一并提供 `LICENSE-APACHE-2.0.txt`。仓库里它就在本目录；`dist/` 中的 `LICENSE` 是主体项目的 MIT，与这里不是一回事。
- 不要修改 jar 内容。修改后再分发会成为自己的衍生版本，Apache-2.0 第 4(b) 条要求标注修改。
- 上游版权声明在 jar 的 `META-INF/MANIFEST.MF` 与各 `.class` 文件头中，原样保留即可。
