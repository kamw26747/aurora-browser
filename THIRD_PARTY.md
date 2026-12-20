# 第三方代码与来源声明

本仓库的内核补丁(`kernel/patches/`)**不是全部原创**,其中相当一部分移植自以下开源项目。
凡拷贝或改写自上游的补丁,一律在补丁文件头保留原始版权与许可证声明,并在此登记来源与版本。

| 来源项目 | 许可证 | 取用版本 | 取用内容 | 落点 |
|---|---|---|---|---|
| [adryfish/fingerprint-chromium](https://github.com/adryfish/fingerprint-chromium) | BSD-3-Clause | tag `148.0.7778.215`(Chromium 148.0.7778.215) | `patches/extra/fingerprint/` 下 18 条指纹补丁(开关定义、UA/UA-CH、Canvas 读回与导出、文本度量、ClientRects、WebGL、Audio、字体、时区、硬件并发/内存、webdriver/headless/shadow-root) | `kernel/patches/`(逐条 rebase 到本仓库基线,见 docs/04) |
| [ungoogled-software/ungoogled-chromium](https://github.com/ungoogled-software/ungoogled-chromium) | BSD-3-Clause | 跟随上线时选定的主线版本 | `patches/core/ungoogled-chromium/` 中的去 Google / 关遥测 / 关字段试验 / 关崩溃上报 / 隐私沙盒 / DoH 等补丁(选摘) | `kernel/patches/`(计划中) |

## 明确不取用的来源

| 项目 | 许可证 | 原因 |
|---|---|---|
| [uazo/cromite](https://github.com/uazo/cromite)、bromite/bromite | GPL-3.0 | 传染性许可证:一旦拷贝其补丁代码,整个 APK 的再分发即受 GPL-3.0 约束。**仅作为 Android 适配思路参考,不拷贝代码。** |
| [ungoogled-software/ungoogled-chromium-android](https://github.com/ungoogled-software/ungoogled-chromium-android) | GPL-3.0 | 同上;仅参考其 Android 构建参数 |

## 规则

1. 新增移植补丁时,必须同步更新本表(项目、许可证、版本/commit、补丁文件名)。
2. 补丁头部保留 `Copyright (c) <year> <upstream authors>` 与本仓库的修改说明。
3. 不引入 GPL/AGPL 代码;确实需要其实现时,按"读思路重写"处理,并在本表"明确不取用"一节说明。
