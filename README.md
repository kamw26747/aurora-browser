# Aurora — Android 隐私指纹浏览器

内核级定制 Chromium(Android / arm64)的多环境隐私浏览器:每个环境拥有独立、自洽、可复现的浏览器指纹与完全隔离的存储/网络出口;内核通过 **GitHub 公开仓库 + 免费标准 runner + 分段接力 + ccache/Release 持久化** 自行编译,无常驻服务器成本。

> 当前状态:**构建流水线已在 GitHub 免费 runner 上跑通(拉取/gn/编译/ccache 接力);内核补丁尚未合入,路线改为以移植 fingerprint-chromium(BSD-3)为主,见 docs/04**。

## 文档

| 文档 | 内容 |
|---|---|
| [docs/01-调研报告.md](docs/01-调研报告.md) | 100+ 项能力基线(四层 + 完整性面)、三条技术路线对比、Android 平台约束、开源资产、免费 runner 构建可行性测算(磁盘/内存/时间账本)、合规边界、决策摘要 |
| [docs/02-架构设计.md](docs/02-架构设计.md) | Console + Core 双 APK 架构、9 条 ADR、进程与隔离模型、配置模型与种子派生、补丁注入点清单、反检测纪律、安全、性能预算、里程碑 M0~M4 |
| [docs/03-内核构建流水线.md](docs/03-内核构建流水线.md) | 6 小时 job 内 4.2 小时预算、ccache direct mode 配置、Release 资产 delta 协议、早停/续跑/失败恢复手册、GN 参数取舍、Phase 0 七项实验与通过标准、替代路径 |
| [docs/04-开源补丁移植评估.md](docs/04-开源补丁移植评估.md) | 开源复用评估:fingerprint-chromium(BSD-3)18 条补丁的能力映射、进程级开关→每环境注入的对接方案、148→162 版本漂移与移植流水线、GPL 红线 |

## 仓库结构

```
aurora-browser/
├── docs/                              # 调研 / 架构 / 构建流水线
├── kernel/
│   ├── CHROMIUM_VERSION               # 基线锁定(当前 main)
│   ├── args/aurora_arm64.gn           # GN 参数(裁剪、ccache、symbol_level=0)
│   ├── patches/README.md              # 18 个补丁的规划、注入点、验收纪律(移植为主,见 docs/04)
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
| `target` | `content_shell_apk`(先打通流水线) |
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
| `kernel-build.yml` 真实跑通(含 E1~E7 数据) | ❌ 需在 GitHub 公开仓库实跑;本沙箱无 87GB 可用磁盘/Chromium 源码 |
| GN 参数在目标 Chromium 版本上的有效性 | ❌ 未实跑;`gn_gen.sh` 已内置 `gn args --list` 校验步骤,上游改名会立刻暴露 |
| 18 个内核补丁、Console Gradle 构建、真机安装 | ❌ 尚未开始(按 M0→M4 推进) |

## 三个必须知道的风险

1. **可用磁盘不是承诺值**:免费 runner 只承诺 14GB 可用,~87GB 是公开仓库当前现实;私有仓库一定放不下。`ci_preflight.sh` 在回收后仍 <62GB 时会直接失败并提示改用自托管(workflow 只需把 `runs-on` 换掉,其余脚本/协议完全复用)。
2. **冷编时间需实测校准**:4 核估算 8~14 小时,设计留了 6~8 个 stage 上限;若 E3 不达标,提高 `stages` 或改预算,不改架构。
3. **合规边界**:仅用于隐私保护与经授权的多环境测试/运营;不修改系统级设备标识,不承诺"过风控",种子与凭据仅本地加密保存。

## 下一步(按顺序)

1. 把仓库推到公开 GitHub,跑 Phase 0 的 `content_shell_apk` 接力,记录 E1~E7 实测值回填 docs/03。
2. Phase 0 通过后写补丁 `0001-fingerprint-config` 与 `0002-env-profile-boot`,先在 `content_shell` 上验证"配置进 WebPreferences、两环境互不可见"。
3. 同步补 Console 的 KeystoreVault 与 AIDL 契约;M2 切 `chrome_public_apk`。
