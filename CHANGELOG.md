# Changelog

All notable changes to DualInit + BankMode are documented here.

## [2.0.0] - 2026-12-11
### Added
- Merged `dual-init` (`boot-switcher/`) and `bankmode-app` (`app/`) into a single cohesive open-source monorepo with unified CI, documentation, and hygiene tests.
- Bilingual plain-language `README.md` (Chinese) and `README.en.md` (English) with unified architecture diagram.
- 3-step quick onboarding card inside BankMode UI and clearer DualInit return-path guidance.

### Changed
- Removed legacy `dd` partition-flashing UI and SHA-256 verification code completely: BankMode now focuses strictly on DualInit's zero-partition-write single-slot dual-mode switching (closest possible stock ROM behavior on unlocked bootloader, with on-device round-trip back to Work Mode).
- Fixed mode-button highlight logic so queued transitions can be reversed cleanly before rebooting.
- Updated app subtitle to `双态启动切换 · DualInit 伴侣应用`.

## [1.0.0] - 2026-11-28
### Added
- DualInit `v5.11` Magisk v31.1 fork patch (Bank mode clean SELinux policy + Root mode module `sepolicy.rule` loading + Android 17 `dex2oat` memfd fix).
- BankMode companion app with Direct-Boot + FUSE dual flag writing, `su`/Shizuku reboot bridge, and one-shot Auto-Bank app launcher.
