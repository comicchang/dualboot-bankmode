package com.ooxxcc.bankmode;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;

/**
 * 基于内核只读 /proc/sys/kernel/random/boot_id 与 DE 偏好的启动模式裁决器。
 *
 * 目的：在银行态保持零额外文件/挂载/属性残留的前提下，严格区分
 * 「用户主动触发的一次性银行态 (BANK_KSU_ONCE)」与「未检测到 Root 的异常/原厂态 (UNEXPECTED_UNROOTED)」，
 * 杜绝启动链回退或模块加载失败被伪装成正常银行模式。
 */
public final class BootModeTracker {

    public enum Mode {
        WORK_ROOT,
        WORK_SU_UNAUTH,
        BANK_LEGACY_DUAL,
        BANK_KSU_ONCE,
        UNEXPECTED_UNROOTED
    }

    public static final class EvalResult {
        public final Mode mode;
        public final String nextPendingFromBootId;
        public final String nextConfirmedBankBootId;

        public EvalResult(Mode mode, String nextPendingFromBootId, String nextConfirmedBankBootId) {
            this.mode = mode;
            this.nextPendingFromBootId = nextPendingFromBootId;
            this.nextConfirmedBankBootId = nextConfirmedBankBootId;
        }
    }

    private static final String PREF_NAME = "ksudual_boot_tracker";
    private static final String KEY_PENDING_FROM = "pending_bank_from_boot_id";
    private static final String KEY_CONFIRMED_BANK = "confirmed_bank_boot_id";
    private static final String BOOT_ID_PATH = "/proc/sys/kernel/random/boot_id";

    private BootModeTracker() {
    }

    public static boolean isLegacyDualState(String dualState) {
        return "bank".equals(dualState) || "root".equals(dualState);
    }

    /** 纯函数状态裁决（供真机与 JVM 单测共用）。 */
    public static EvalResult evaluate(
            boolean hasRoot,
            boolean suPresent,
            String dualState,
            String currentBootId,
            String pendingFromBootId,
            String confirmedBankBootId) {
        String cur = normalize(currentBootId);
        String pending = normalize(pendingFromBootId);
        String confirmed = normalize(confirmedBankBootId);

        if (hasRoot) {
            // 同一次启动内刚排队进银行态（或罕见 boot_id 不可读）时保留 pending 跨重启存活；
            // 若已是新一次启动且恢复工作态，清除陈旧 pending
            String keepPending = (pending != null && (cur == null || pending.equals(cur))) ? pending : null;
            return new EvalResult(Mode.WORK_ROOT, keepPending, null);
        }
        if ("bank".equals(dualState)) {
            return new EvalResult(Mode.BANK_LEGACY_DUAL, null, confirmed);
        }
        if (cur != null) {
            if (cur.equals(confirmed)) {
                return new EvalResult(Mode.BANK_KSU_ONCE, null, confirmed);
            }
            if (pending != null && !pending.equals(cur)) {
                // 优先于 suPresent 裁决：避免陈旧 su 文件残留把已预期的一次性银行态误判成工作态
                return new EvalResult(Mode.BANK_KSU_ONCE, null, cur);
            }
        }
        if (suPresent) {
            return new EvalResult(Mode.WORK_SU_UNAUTH, pending, null);
        }
        // 未授权也无对应预期：绝不伪装为银行模式
        return new EvalResult(Mode.UNEXPECTED_UNROOTED, null, null);
    }

    public static String readKernelBootId() {
        try (BufferedReader r = new BufferedReader(new FileReader(BOOT_ID_PATH))) {
            return normalize(r.readLine());
        } catch (IOException e) {
            return null;
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        Context dp = ctx.createDeviceProtectedStorageContext();
        return dp.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public static synchronized void markBankBootPending(Context ctx) {
        String bootId = readKernelBootId();
        if (bootId == null) {
            return;
        }
        prefs(ctx).edit()
                .putString(KEY_PENDING_FROM, bootId)
                .remove(KEY_CONFIRMED_BANK)
                .commit();
    }

    public static synchronized void clearPending(Context ctx) {
        prefs(ctx).edit()
                .remove(KEY_PENDING_FROM)
                .commit();
    }

    public static synchronized Mode resolve(Context ctx, boolean hasRoot, boolean suPresent, String dualState) {
        SharedPreferences p = prefs(ctx);
        String curBootId = readKernelBootId();
        String pending = p.getString(KEY_PENDING_FROM, null);
        String confirmed = p.getString(KEY_CONFIRMED_BANK, null);

        EvalResult res = evaluate(hasRoot, suPresent, dualState, curBootId, pending, confirmed);
        SharedPreferences.Editor ed = p.edit();
        if (res.nextPendingFromBootId == null) {
            ed.remove(KEY_PENDING_FROM);
        } else {
            ed.putString(KEY_PENDING_FROM, res.nextPendingFromBootId);
        }
        if (res.nextConfirmedBankBootId == null) {
            ed.remove(KEY_CONFIRMED_BANK);
        } else {
            ed.putString(KEY_CONFIRMED_BANK, res.nextConfirmedBankBootId);
        }
        ed.commit();
        return res.mode;
    }

    private static String normalize(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
