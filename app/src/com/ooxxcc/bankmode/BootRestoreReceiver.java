package com.ooxxcc.bankmode;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 开机自同步接收器（directBootAware）：
 * - 仅在确认为银行模式（DualInit 银行态或 KSU-Dual 已预期的一次性银行态）时，若调试开关仍开启则免 Root 关闭；
 * - 切回工作模式后：若存在进银行模式前保存的 adb_restore 快照，自动恢复原调试开关；
 * - 处于 UNEXPECTED_UNROOTED（工作模式加载失败或普通无 Root 机）时，不误判为银行模式、不误关 ADB。
 */
public final class BootRestoreReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            return;
        }
        final Context app = context.getApplicationContext();
        final PendingResult pr = goAsync();
        new Thread(() -> {
            try {
                String dualState = AdbGuard.readDualState();
                boolean hasRoot = AdbGuard.hasSuRoot();
                boolean suPresent = AdbGuard.hasSuBinary();
                BootModeTracker.Mode mode = BootModeTracker.resolve(app, hasRoot, suPresent, dualState);

                if (mode == BootModeTracker.Mode.BANK_LEGACY_DUAL
                        || mode == BootModeTracker.Mode.BANK_KSU_ONCE) {
                    if (AdbGuard.isAutoDisableEnabled(app) && AdbGuard.readState(app).anyEnabled()) {
                        AdbGuard.disableForBankMode(app, null);
                    }
                    return;
                }
                boolean legacyWork = BootModeTracker.isLegacyDualState(dualState)
                        && mode == BootModeTracker.Mode.WORK_SU_UNAUTH;
                if ((mode == BootModeTracker.Mode.WORK_ROOT || legacyWork) && AdbGuard.hasSnapshot(app)) {
                    AdbGuard.restoreForWorkMode(app, AdbGuard::execSu);
                }
            } catch (Throwable ignored) {
            } finally {
                pr.finish();
            }
        }, "BankMode-boot-sync").start();
    }
}
