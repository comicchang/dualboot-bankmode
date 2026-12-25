<div align="center">

<img src="docs/assets/icon.svg" width="84" height="84" alt="DualBoot BankMode Icon" />

# dualboot-bankmode（DualInit + BankMode）

**一份 `init_boot` 镜像，一键切换「工作模式（完整 Root）」与「银行模式（纯净原厂态）」**

**简体中文** | [English](README.en.md)

[![License: MITNC-1.1 + GPL-3.0 (Magisk patch)](https://img.shields.io/badge/License-MITNC--1.1%20%2F%20GPL--3.0%20patch-red.svg)](NOTICE)
[![Magisk Base: v31.1](https://img.shields.io/badge/Magisk-v31.1-purple.svg)](boot-switcher/patches/dual-init-magisk-fork.patch)
[![Android 17 / HyperOS](https://img.shields.io/badge/Android-17%20%2F%20HyperOS-green.svg)](docs/DESIGN.md)
[![Offline CI](https://img.shields.io/badge/CI-Offline%20Hygiene-brightgreen.svg)](.github/workflows/ci.yml)

[解决什么问题](#解决什么问题) · [两种模式对比](#工作模式-vs-银行模式) · [三步上手](#三步上手) · [常见问题](#常见问题-faq) · [离线构建](#离线验证与构建)

</div>

---

## 解决什么问题

很多银行、证券、支付类 App 的本地风控（RASP）不仅查 `su` 和 Zygisk，还会核对 **SELinux 策略哈希** 与 `/data/adb` 痕迹。单纯靠隐藏插件往往按下葫芦浮起瓢，一升级就闪退或报环境不安全。

**DualInit + BankMode** 把底层启动器（`boot-switcher/`）和手机端控制应用（`app/`）整合在同一个项目里，用「双态启动」彻底绕开猫鼠游戏：

- **平时日常用「工作模式」**：完整 Magisk、Xposed/Vector 模块和自定义插件照常运行。
- **要办银行业务时切「银行模式」**：开机阶段就不注入 Magisk、不改一行 SELinux 策略、隐藏 `/data/adb`，系统行为与原厂未 Root 镜像一致。
- **来回切换不插电脑**：同一份 `init_boot` 镜像承载两种模式，在手机里点一下按钮再重启即可来回切换，不需要反复 `fastboot` 刷机。

## 架构一览

<p align="center">
  <img src="docs/assets/architecture-overview.svg" alt="DualInit + BankMode 架构图" width="100%" />
</p>

## 工作模式 vs 银行模式

| 维度 | 工作模式（Root Mode） | 银行模式（Bank Mode） |
|---|---|---|
| 启动标志内容 | `mode` 文件为 `root` | `mode` 文件为 `bank` 或不存在（默认安全） |
| Magisk / `su` / Xposed | 完整加载，自动加载启用模块的 `sepolicy.rule` | 完全不加载，无 `su`、无 Zygisk 注入 |
| SELinux 策略 | 正常加载模块规则，含 Android 17 `dex2oat` memfd 修复 | 零 live-patch，与原厂策略哈希一致 |
| `/data/adb` 目录 | 正常可见 | 启动早期屏蔽 |
| 切回另一模式 | 打开 BankMode 点「→ 银行模式」并重启 | 打开 BankMode 点「→ 工作模式」并重启（无需电脑） |

## 三步上手

> **刷机前必读**：先从官方线刷包提取并备份你当前系统版本的原厂 `init_boot.img`，确认电脑 `fastboot` 可正常识别设备。详细救砖步骤见 [docs/FLASH_RUNBOOK.md](docs/FLASH_RUNBOOK.md)。

1. **打包并刷入双态镜像（`boot-switcher/`）**：
   按下方 [离线验证与构建](#离线验证与构建) 构建 `magiskinit` / `init-ld`，用 `boot-switcher/repack.sh` 对你当前版本的原厂 `init_boot.img` 打包产出 `dual_init_boot.img`，通过 `fastboot flash init_boot dual_init_boot.img` 刷入。
2. **安装伴侣应用（`app/`）**：
   安装 `BankMode.apk`。打开后顶部卡片会直观显示「当前模式」和「下次启动模式」。
3. **一键切换并重启**：
   - 点 **「→ 银行模式」** 或 **「→ 工作模式」**，应用会自动把标志原子双写到 FUSE 外部目录与 Direct-Boot 目录。
   - 点 **「立即重启」**（有 `su` 或已授权 Shizuku 时自动重启；无特权通道时长按电源键手动重启即可）。
   - 也可以用 **「自动过银行」**：选好目标银行 App → 自动排队银行模式并重启 → 开机后一次性自动拉起该银行 App。

## 常见问题 FAQ

**银行模式下没有 Root，怎么切回工作模式？**
不需要 Root 也不需要电脑。BankMode 写入的 `mode` 标志位于应用专属目录，无 Root 也能正常写入；在银行模式下打开 BankMode 点「→ 工作模式」再长按电源键重启即可回到工作模式。

**为什么没有用「切换 A/B 槽」或「DD 刷分区」？**
- 切 A/B 槽在无 Root 的银行态下无法于手机端切回工作态，且每次 OTA 升级后两槽系统版本不一致，强切易触发回滚保护。
- 直接 `dd` 覆写分区需要推送原厂镜像和做 SHA 校验，误操作风险高。
- DualInit 单槽双态完全规避了这两个痛点：永远运行在当前活动槽，App 只写一个 4 字节模式标志，零分区写入、零 SHA 校验、银行态也能直接一键切回工作态。

**手机升级系统（OTA）后怎么处理？**
升级后系统会覆盖原厂 `init_boot`。从新版本固件提取新的原厂 `init_boot.img`，重新跑一次 `boot-switcher/repack.sh` 刷入即可。

## 目录结构

| 路径 | 用途 |
|---|---|
| `boot-switcher/` | DualInit `v5.11`（Magisk v31.1 分支补丁、`build.sh`、`repack.sh`、`tools/dual_repack.py`） |
| `app/` | BankMode Android 伴侣应用源码（`MainActivity.java`、`ShizukuHelper.java`、`build.sh`） |
| `docs/` | [刷机与救砖手册](docs/FLASH_RUNBOOK.md)、[架构设计](docs/DESIGN.md)、[根因分析](docs/ROOTCAUSE.md)、[验证记录](docs/FIXVERIFY.md) |
| `tests/` | 离线脱敏守卫、二进制白名单、补丁完整性与 `inject_dex.py` 单元测试 |

## 离线验证与构建

```bash
# 1. 运行离线门禁测试（零设备依赖，10 秒内完成）
make check

# 2. 构建 BankMode 伴侣 APK（需配置本机 AOSP prebuilts 与 Android build-tools）
mkdir -p .envs/config && cp .env.example .envs/config/build.env
chmod 600 .envs/config/build.env
ALLOW_NEW_KEYSTORE=1 make build-app

# 3. 构建并打包 DualInit 双态 init_boot.img（需在 boot-switcher/ 下克隆 Magisk v31.1）
./boot-switcher/build.sh
./boot-switcher/repack.sh <stock_init_boot.img> \
  boot-switcher/out/arm64-v8a/magiskinit \
  boot-switcher/out/arm64-v8a/init-ld \
  boot-switcher/out/dual_init_boot.img \
  <reference_magisk_init_boot.img>
```

## 开源协议与免责声明

- 仓库默认（`app/` 与 `boot-switcher/` 内自研 `ksu-dual/`、`tools/`、`repack.sh`、`diag/` 等全部自研代码与文档）采用 [MITNC-1.1](LICENSE)（`LicenseRef-MITNC-1.1`）；仅针对上游 Magisk v31.1 的补丁目录 `boot-switcher/patches/`（`dual-init-magisk-fork.patch`）单独采用 [GPL-3.0](boot-switcher/patches/LICENSE)；详见 [NOTICE](NOTICE)。
- 本项目不分发任何厂商原厂固件镜像、专有二进制或签名密钥。底层分区刷写存在风险，请务必在自有合法设备上先完成原厂镜像备份并核对槽位。
