<div align="center">

<img src="docs/assets/icon.svg" width="84" height="84" alt="DualBoot BankMode Icon" />

# dualboot-bankmode (DualInit + BankMode)

**One `init_boot` image, two clean Android profiles: switch between Full Root Work Mode and Stock-Clean Bank Mode on-device.**

[简体中文](README.md) | **English**

[![License: MITNC-1.1 + GPL-3.0 (Magisk patch)](https://img.shields.io/badge/License-MITNC--1.1%20%2F%20GPL--3.0%20patch-red.svg)](NOTICE)
[![Magisk Base: v31.1](https://img.shields.io/badge/Magisk-v31.1-purple.svg)](boot-switcher/patches/dual-init-magisk-fork.patch)
[![Android 17 / HyperOS](https://img.shields.io/badge/Android-17%20%2F%20HyperOS-green.svg)](docs/DESIGN.md)
[![Offline CI](https://img.shields.io/badge/CI-Offline%20Hygiene-brightgreen.svg)](.github/workflows/ci.yml)

[Why This Exists](#why-this-exists) · [Profile Comparison](#work-mode-vs-bank-mode) · [3-Step Quickstart](#3-step-quickstart) · [Offline Verification](#offline-verification--build)

</div>

---

## Why This Exists

Strict banking and payment apps inspect more than `su` or Zygisk — many verify live **SELinux policy hashes** and `/data/adb` presence. Hiding modules alone quickly turns into an endless cat-and-mouse game.

**DualInit + BankMode** combines the early-boot `init_boot` switcher (`boot-switcher/`) and its Android control app (`app/`) into one unified repository:

- **Work Mode (Root)**: Normal Magisk + enabled modules + `sepolicy.rule` loading for daily customization.
- **Bank Mode (Clean)**: Zero SELinux live-patching, no `su`, no Zygisk, and `/data/adb` hidden from early boot — matching stock policy behavior.
- **On-Device Round-Trip**: Both profiles live inside the same `init_boot` image. Tap once in BankMode and reboot — no PC or OTG cable needed to switch back and forth.

## Architecture

<p align="center">
  <img src="docs/assets/architecture-overview.svg" alt="DualInit + BankMode Architecture" width="100%" />
</p>

## Work Mode vs Bank Mode

| Aspect | Work Mode (`root`) | Bank Mode (`bank` / default) |
|---|---|---|
| Mode flag | `mode` contains `root` | `mode` contains `bank` or is absent |
| Magisk / `su` / Xposed | Full Magisk + module `sepolicy.rule` | Disabled; zero injection |
| SELinux policy | Module rules loaded + Android 17 `dex2oat` memfd fix | Zero live-patch; matches stock policy hash |
| Returning to other mode | Tap **→ Bank Mode** in app & reboot | Tap **→ Work Mode** in app & reboot (no root required) |

## 3-Step Quickstart

> Always back up your exact firmware's stock `init_boot.img` and verify `fastboot` connectivity before flashing. See [docs/FLASH_RUNBOOK.md](docs/FLASH_RUNBOOK.md).

1. **Build & flash the dual-mode `init_boot.img`** using `boot-switcher/build.sh` and `boot-switcher/repack.sh`.
2. **Install `BankMode.apk`** built from `app/`.
3. **Tap a target profile & reboot**: BankMode writes the flag atomically to both FUSE external storage and Direct-Boot storage, then reboots via `su`, Shizuku, or manual power-key prompt. You can also use **Auto-Bank** to switch, reboot, and launch a chosen banking app once automatically.

## Offline Verification & Build

```bash
# 1. Run offline hygiene, sanitization, patch & inject_dex checks
make check

# 2. Build BankMode APK
mkdir -p .envs/config && cp .env.example .envs/config/build.env
chmod 600 .envs/config/build.env
ALLOW_NEW_KEYSTORE=1 make build-app
```

## License & Disclaimer

All original components in this repository (`app/`, `boot-switcher/ksu-dual/`, `boot-switcher/tools/`, `boot-switcher/repack.sh`, `boot-switcher/diag/`, and docs) are licensed under [MITNC-1.1](LICENSE) (`LicenseRef-MITNC-1.1`). Only `boot-switcher/patches/` (`dual-init-magisk-fork.patch`, derived from Magisk v31.1) is separately licensed under [GPL-3.0](boot-switcher/patches/LICENSE). See [NOTICE](NOTICE) for full details. No OEM firmware images, proprietary binaries, or signing keys are distributed here.
