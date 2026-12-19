package com.ooxxcc.bankmode;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 开机自同步接收器（directBootAware）：
 * - 进入 DualInit 银行模式（/dev/.dualstate == "bank"）时：若调试开关仍开启，立即免 Root 真实关闭，
 *   确保即便用户手动按电源键重启进银行态也没有 ADB 残留；
 * - 切回工作模式后：若存在进银行模式前保存的 adb_restore 快照，自动恢复原调试开关。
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
                if ("bank".equals(dualState)) {
                    if (AdbGuard.isAutoDisableEnabled(app) && AdbGuard.readState(app).anyEnabled()) {
                        AdbGuard.disableForBankMode(app, null);
                    }
                    return;
                }
                if (AdbGuard.hasSnapshot(app) && (AdbGuard.hasSuBinary() || AdbGuard.hasSuRoot())) {
                    AdbGuard.restoreForWorkMode(app, AdbGuard::execSu);
                }
            } catch (Throwable ignored) {
            } finally {
                pr.finish();
            }
        }, "BankMode-boot-sync").start();
    }
}
