# v5.2 刷机 Runbook（2026-10-30 执行）

## 目标
刷入 `init_boot_a_dual_FINAL_v5.2.img`（sha256 `6f432ada09795874c00b0b969ee48cffb287899b375130a5ded2ca7547a5c5e4`），
恢复 root（工作）模式的完整功能（netd SELinux 上下文修复 + 应用内重启触发）。

## 0. 现状
手机当前 = bank 模式（stock 健康态，银行 app 全过）。flag 文件 = "bank"。

## 1. 刷入（2 分钟）
```bash
# Windows（镜像已暂存 C:\Users\ooxx\AppData\Local\Temp\）
adb reboot bootloader
fastboot flash init_boot C:\Users\ooxx\AppData\Local\Temp\dual_v52.img
fastboot reboot
```
预期：开机进 bank 模式（flag=bank 不变），系统正常。

## 2. 验收矩阵
### 2a. bank 回归（本次开机即验）
```bash
adb shell 'getprop sys.boot_completed; ps -A | grep -ci magiskd; grep -ci magisk /proc/mounts; cat /sys/fs/selinux/enforce'
```
预期：1 / 0 / 0 / 1（与 v5.1 bank 态一致）。

### 2b. root 模式（核心验收——netd 稳定性）
```bash
# 写 root 标志（app 一键 或 adb）：
adb shell am force-stop com.ooxxcc.bankmode
adb shell 'am start -n com.ooxxcc.bankmode/.MainActivity --es flag root'
adb reboot
# 开机后（约 100s）：
adb shell 'getprop sys.boot_completed; pidof netd; pidof system_server'
adb shell 'su -c id'                    # 预期 uid=0
adb shell '/system/bin/magisk -v'        # 预期 31.1:MAGISK:R
adb shell 'logcat -d -b crash | grep -c "Fatal signal"'   # 预期 0（无 netd 风暴！）
```
- netd pid 单实例稳定、system_server pid 稳定（间隔 10s 两次采样相同）= 修复生效。

### 2c. 投屏白名单（原始目标）
```bash
adb shell am force-stop com.miui.carlink   # 后启动 carlink（或等用户用车/打开）
su -c "grep -h 'hooks installed\|synthetic' /data/adb/lspd/log/modules_*.log | tail -3"
```
预期：`hooks installed: …` + `synthetic whitelist built: 139 launcher apps`。

### 2d. 应用内重启
BankMode app → 任意切换按钮 → 弹窗 [立即重启] → 观察 3 秒内自动重启（dm-late 消费 cmd 文件）。

## 3. 回退（若 v5.2 异常）
| 症状 | 动作 |
|---|---|
| 卡开机/系统病态 | 长按电源 10 秒 → 电源+音量上 进 fastboot → 刷 `stock_init_boot.img`（70daeab5，Windows 暂存目录同在） |
| root 态异常但 bank 正常 | app/adb 写 `flag=bank` 重启回 bank |
| adb 救急 | `adb shell su -c "printf bank > /data/user_de/0/com.ooxxcc.bankmode/files/mode"` + `adb reboot` |

## 4. 镜像对照表（均在 C:\Users\ooxx\AppData\Local\Temp\ 与 work/{img,dual-init/out}/）
| 文件 | sha256 前缀 | 说明 |
|---|---|---|
| dual_v52.img | 6f432ada | ✅ 目标：双态修复版（root 全功能） |
| stock_init_boot.img | 70daeab5 | 救砖：纯 stock bank 态 |
| dual_v51.img | 65e2574d | 旧版（root 态 netd 缺陷，仅应急） |
| dual_v4.img | 7eea2130 | 更旧（root 半残，仅应急） |

## 5. 根因备忘（已双源闭环）
镜像树新建软链带 `u:object_r:tmpfs:s0` → enforcing 下 netd/init exec 被拒 → abort 风暴 → 卡开机。
v5.2 = copy_selinux_context() 逐条目复制原件上下文（fail-closed）+ enforce 后置 + 完整性审计 + 上下文/软链/动态 exec 三类沙箱压测（FIXVERIFY.md 全记录）。
