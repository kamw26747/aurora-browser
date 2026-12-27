# Aurora — Android 隐私指纹浏览器

内核级定制 Chromium(Android / arm64)的多环境隐私浏览器:每个环境拥有独立、自洽、可复现的浏览器指纹与完全隔离的存储/网络出口;内核通过 **GitHub 公开仓库 + 免费标准 runner + 分段接力 + ccache/Release 持久化** 自行编译,无常驻服务器成本。

> 当前状态:**`main` 主线已切 `chrome_public_apk`(Aurora Chrome,M2a 单槽);M2 单 APK 路线在 `m/single-apk` 分支推进(内嵌管理台 + 单进程多 Profile),补丁队列已到 74 条(`0001`~`0072`,含 0040~0071 环境引导/换环境握手/标签隔离/多 Profile 控制面与暖聚焦/单 APK 收口/状态健壮性/暖进程 pending 与 registry 守卫/`singleInstancePerTask` 启动模式/`bootId` 读取修复/换环境派发失败回滚/暖聚焦前台窗口校验回退/自启 Intent 强制新任务保证内部 extras 送达),全部在锁定基线 `b31e66e` 上顺序重放通过。M2 内核侧 0064~0069 与管理台侧 PR #15 已处理暖聚焦 feature 时机、`selfTest` 假阳性、状态 `bootId`/`windowCount`/迁移循环、删除环境 Profile 目录残留、暖进程 `!sAuroraEnvApplied` 丢弃 pending、`launchMode` 门槛与 `bootId` 恒空(0069,模拟器冒烟实测 `/proc/sys/kernel/random/boot_id` 已能读入状态);切换环境修复(0070~0072,管理台 watcher:open/focus 唤醒 `MULTIPLE_TASK`、等内核写 running 再切 `last_active_env`、`windowCount` 读真实计数,内核:冷启派发失败回滚、暖聚焦校验前台窗口失败回退冷启、自启 Intent 加 `MULTIPLE_TASK` 避免被旧环境任务吸收丢 extras,冒烟补暖进程 env1→env2 切换断言与 4 条 harness 断言修复)已落分支并通过验收:x64 重建 run 52104756892 成功出包(`aurora-chrome-x64.apk` 413,452,737B,sha256 `2d721ca61abe9c75dfb62fe85032837cd8f22a4f956dba09831ac8d3a9536b1a`,与 `.sha256` 一致);模拟器冒烟 run 52113048521 通过(`ASSERTIONS pass=151 fail=0`,含暖进程 env1→env2 切换、PendingEnv/迁移/状态/关闭等全量断言);PR #22 `checks`(push+pull_request)全绿、mergeable clean,待终审合并。此前模拟器冒烟 run 52059296968 为 37 PASS/7 FAIL,失败项已由 0064~0072 与冒烟 harness 修复收口。Shell 41 补丁产物(`aurora-core-*`)保留作回退。项目整体以 GPL-3.0-or-later 发布,源码与补丁来源见 [THIRD_PARTY.md](THIRD_PARTY.md)。**

## 文档

| 文档 | 内容 |
|---|---|
| [docs/01-调研报告.md](docs/01-调研报告.md) | 100+ 项能力基线(四层 + 完整性面)、三条技术路线对比、Android 平台约束、开源资产、免费 runner 构建可行性测算(磁盘/内存/时间账本)、合规边界、决策摘要 |
| [docs/02-架构设计.md](docs/02-架构设计.md) | Console + Core 双 APK 架构、9 条 ADR、进程与隔离模型、配置模型与种子派生、补丁注入点清单、反检测纪律、安全、性能预算、里程碑 M0~M4 |
| [docs/03-内核构建流水线.md](docs/03-内核构建流水线.md) | 6 小时 job 内 4.2 小时预算、ccache direct mode 配置、Release 资产 delta 协议、早停/续跑/失败恢复手册、GN 参数取舍、Phase 0 七项实验与通过标准、替代路径 |
| [docs/04-开源补丁移植评估.md](docs/04-开源补丁移植评估.md) | 开源复用评估:fingerprint-chromium(BSD-3)18 条补丁的能力映射、`components/ungoogled` 前置依赖、进程级开关→每环境注入、148→162 漂移与移植流水线、**GPL-3.0 后的可取用清单** |
| [docs/05-移动端UI设计.md](docs/05-移动端UI设计.md) | Console 的 Compose 界面:信息架构、4 个屏幕规格、设计 token、适配(600dp/200% 字号/RTL/edge-to-edge)、无障碍、代码对应表 |
| [docs/06-待办清单.md](docs/06-待办清单.md) | 完整待办:内核补丁队列、Console/Core 应用层、构建流水线、真机验证、工程与合规,按优先级与依赖排序 |
| [docs/07-剩余路线图.md](docs/07-剩余路线图.md) | 分轮路线图与完成记录(R1~R4 已收口、R5/R6 待推进),每轮验收断言、构建纪律、已知缺口与冻结清单 |
| [docs/08-形态决策.md](docs/08-形态决策.md) | R5 形态决策与 M2 执行记录:已拍板切 `chrome_public_apk`(Aurora Chrome),含 P0~P4 补丁(0040~0045)、构建与 ReDroid 验收数据、回退路径 |

## 仓库结构

```
aurora-browser/
├── docs/                              # 调研 / 架构 / 构建流水线
├── kernel/
│   ├── CHROMIUM_VERSION               # 基线锁定(当前 main)
│   ├── args/aurora_arm64.gn           # GN 参数(裁剪、ccache、symbol_level=0)
│   ├── patches/README.md              # 48 条补丁的规划、注入点、验收纪律(移植为主,见 docs/04)
│   └── aurora/fingerprint/            # 内核侧指纹核心(C++17,可独立编译单测)
├── schema/
│   ├── fingerprint_profile.schema.json
│   └── profiles/*.json                # 3 个自洽人格样例(手机/平板/桌面仿真)
├── scripts/                           # 预检回收 / 拉取 / gn / 预算内 ninja / 打包
├── tools/ccache_relay.py              # Release 分片 delta 缓存协议 + 单测
├── console/                           # Kotlin 控制端骨架
└── .github/workflows/
    ├── kernel-build.yml               # 分段接力主流水线(仅手动触发)
    ├── kernel-ccache-gc.yml           # base+delta 合并压缩与过期清理
    └── checks.yml                     # 纯逻辑测试 + Schema/YAML 校验
```

## 流水线一图流

```
workflow_dispatch(chromium_rev, target, stages, budget)
  └─ preflight(只读预检:磁盘 ≥ 62GB 才放行)
      └─ build 矩阵 stage 1..8(max-parallel: 1)
           ├─ 已有 APK? → 早停成功
           ├─ 回收预装工具(+20~24GB)→ 写 ccache.conf
           ├─ 从 Release ccache-<rev> 按 state.json 还原 delta 分片
           ├─ fetch Chromium(no-history android)→ 打补丁 → gn gen
           ├─ ninja 预算 4.2h(到点 SIGINT 优雅收工,rc=75)
           ├─ 有 APK → 校验签名 → 发 aurora-<rev>
           └─ 无 APK → pack delta(1.8GiB 分片)→ 发 ccache-<rev> → 下一 stage
```

## 快速开始

### 1. 本地跑纯逻辑校验(无需 Chromium)

```bash
# 指纹核心单测
g++ -std=c++17 -O2 -Wall -Wextra -Werror -I kernel/aurora/fingerprint \
    kernel/aurora/fingerprint/aurora_fingerprint.cc \
    kernel/aurora/fingerprint/aurora_fingerprint_test.cc \
    -o /tmp/aurora_fp_test && /tmp/aurora_fp_test

# ccache relay 协议单测
python3 -m unittest discover -s tools/tests -v

# 预检脚本(只读模式)
bash scripts/ci_preflight.sh
```

### 2. 触发内核构建(需把仓库推到 GitHub 公开仓库)

Actions → **kernel-relay** → Run workflow:

| 输入 | Phase 0 建议值 |
|---|---|
| `chromium_rev` | 先填具体版本 tag(便于复现),或 `main` |
| `target` | `chrome_public_apk`(main 主线;回退 Shell 用 `content_shell_apk`) |
| `stages` | `6` |
| `first_stage` | `1` |
| `build_budget_min` | `250` |

跑完后:APK 在 Release `aurora-<rev>`,缓存资产在 `ccache-<rev>`;每 stage 的磁盘、ccache 命中率、耗时都写在 job summary 里,用于核对 docs/03 §6 的 E1~E7。

## 已验证 / 未验证

| 项 | 状态 |
|---|---|
| C++ 指纹核心(SHA/HMAC 已知向量、派生确定性、Canvas/Audio 噪声边界、6 条一致性规则) | ✅ 本地 g++ 13 -Werror 通过,`checks=65569 failures=0` |
| `ccache_relay.py`(分片、增量、还原、校验损坏、compact) | ✅ 3 个 unittest 全部通过 |
| JSON Schema + 3 个样例人格 + 3 个 workflow YAML | ✅ `jsonschema` / `PyYAML` 校验通过 |
| `scripts/*.sh` 语法与预检只读运行 | ✅ `bash -n` 通过;预检脚本在沙箱内 dry-run 正常给出预算 |
| `kernel-build.yml` 真实跑通 | 🚧 已在公开仓库实跑:拉取 8.7min / gn gen 14s / siso 约 7.5 万 edge / ccache 增量打包与还原已通;E1~E7 数据持续回填 docs/03 |
| GN 参数在目标 Chromium 版本上的有效性 | ❌ 未实跑;`gn_gen.sh` 已内置 `gn args --list` 校验步骤,上游改名会立刻暴露 |
| 内核补丁 | ✅ 48 条(`0001`~`0046`,含 0004b/0018b/0018c,0040~0046 为 Chrome 形态)在锁定基线 `b31e66e` 上顺序重放通过(`bash tools/verify.sh full`);Shell 形态用 0001~0039(41 条) |
| Console 构建 | ✅ 0.4.0 `assembleDebug` 出约 24.8MB APK,`testDebugUnitTest` 42 项 + `lintDebug` 通过 |
| Console 真机安装与交互 | ✅ ReDroid(Android 15)已实测 Console→Aurora Chrome 启动、自检回报、切换环境、停止;真机冒烟见 docs/08 §7.6 |

## 三个必须知道的风险

1. **可用磁盘不是承诺值**:免费 runner 只承诺 14GB 可用,~87GB 是公开仓库当前现实;私有仓库一定放不下。`ci_preflight.sh` 在回收后仍 <62GB 时会直接失败并提示改用自托管(workflow 只需把 `runs-on` 换掉,其余脚本/协议完全复用)。
2. **冷编时间需实测校准**:4 核估算 8~14 小时,设计留了 6~8 个 stage 上限;若 E3 不达标,提高 `stages` 或改预算,不改架构。
3. **合规边界**:仅用于隐私保护与经授权的多环境测试/运营;不修改系统级设备标识,不承诺"过风控",种子与凭据仅本地加密保存。

## 下一步(按顺序)

1. ~~推到公开 GitHub 跑 Phase 0~~ ✅ 已推送;接力实测值持续回填 docs/03 的 E1~E7。
2. 写 `0003`(把 15 个开关从全局透传改成按 env 注入渲染进程),随后移植 `002`(UA/UA-CH)与 `018`(时区),在真机上验"渲染进程/Worker/请求头三处一致"。
3. 批量移植 Canvas / 几何 / WebGL / Audio / 字体 / 硬件,再取 Cromite 补 WebRTC 与 DoH。
4. ~~M2 切 `chrome_public_apk`~~ ✅ P4 已合主线;M2 单 APK(内嵌管理台 + 单进程多 Profile)补丁 0060~0072 已落在 `m/single-apk` 分支(PR #22)并通过静态校验 + x64 重建(run 52104756892,sha256 `2d721ca6…`)+ 模拟器冒烟验收(run 52113048521,`pass=151 fail=0`);暖聚焦仅在目标 Profile 已加载时命中,否则仍冷启;暖聚焦后校验前台窗口真切到目标环境,失败回退冷启;后续再推进 R6 Console 产品化(导入导出/代理池/模板)。

## 许可证

**GPL-3.0-or-later** —— 全文见 [LICENSE](LICENSE)。选择 GPL-3.0 是为了能合法复用 GPL 来源的 Android 指纹补丁(Cromite、ungoogled-chromium-android),同时保留 BSD-3 来源(ungoogled-chromium、fingerprint-chromium)的原声明。

- 移植与取用明细、许可证边界(禁止 GPL-2.0-only / AGPL / 无许可证代码)见 [THIRD_PARTY.md](THIRD_PARTY.md)。
- 分发 APK 时须同时提供对应源码(GPL-3.0 §6);本仓库即源码。Chromium 自身仍为 BSD-3,保留其版权声明。
- 如未来需要闭源商业发行,需要换掉全部 GPL 来源 —— 当前路线已不可逆地绑定 GPL。
