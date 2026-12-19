package com.ooxxcc.bankmode;

import android.Manifest;
import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.provider.Settings;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * BankMode 真实 ADB / 无线调试 / 开发者选项守护器：
 * - 切入银行模式前保存当前真实调试开关快照，并将 adb_wifi_enabled / adb_enabled /
 *   development_settings_enabled 真实置为 0，确保银行态完全关闭调试通道；
 * - 切回工作模式开机后自动按快照恢复（先恢复开发者选项，再恢复 USB/无线调试）；
 * - 优先使用标准 WRITE_SECURE_SETTINGS 权限免 Root 生效（银行态同样可直接关闭），无该权限时回落 su。
 */
public final class AdbGuard {

    public static final String KEY_ADB_ENABLED = "adb_enabled";
    public static final String KEY_ADB_WIFI_ENABLED = "adb_wifi_enabled";
    public static final String KEY_DEV_SETTINGS_ENABLED = "development_settings_enabled";

    private static final String PREF_GUARD = "bankmode_adb_guard";
    private static final String KEY_AUTO_DISABLE = "auto_disable_adb_in_bank";
    private static final String SNAP_FILE = "adb_restore";
    private static final File DUALSTATE_FILE = new File("/dev/.dualstate");
    private static final Object IO_LOCK = new Object();

    public interface SuRunner {
        String run(String cmd);
    }

    public static final class State {
        public final boolean adbEnabled;
        public final boolean adbWifiEnabled;
        public final boolean devSettingsEnabled;

        public State(boolean adbEnabled, boolean adbWifiEnabled, boolean devSettingsEnabled) {
            this.adbEnabled = adbEnabled;
            this.adbWifiEnabled = adbWifiEnabled;
            this.devSettingsEnabled = devSettingsEnabled;
        }

        public boolean anyEnabled() {
            return adbEnabled || adbWifiEnabled || devSettingsEnabled;
        }

        public String summary() {
            if (!anyEnabled()) {
                return "已全部关闭（银行洁净）";
            }
            StringBuilder sb = new StringBuilder();
            if (adbEnabled) sb.append("USB 调试");
            if (adbWifiEnabled) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append("无线调试");
            }
            if (devSettingsEnabled) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append("开发者选项");
            }
            return sb.toString();
        }
    }

    private AdbGuard() {
    }

    public static boolean hasWriteSecureSettings(Context ctx) {
        if (ctx == null) return false;
        return ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean isAutoDisableEnabled(Context ctx) {
        Context dp = ctx.createDeviceProtectedStorageContext();
        SharedPreferences sp = dp.getSharedPreferences(PREF_GUARD, Context.MODE_PRIVATE);
        return sp.getBoolean(KEY_AUTO_DISABLE, true);
    }

    public static void setAutoDisableEnabled(Context ctx, boolean enabled) {
        Context dp = ctx.createDeviceProtectedStorageContext();
        dp.getSharedPreferences(PREF_GUARD, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_AUTO_DISABLE, enabled)
                .commit();
    }

    public static State readState(Context ctx) {
        ContentResolver cr = ctx.getContentResolver();
        boolean adb = Settings.Global.getInt(cr, KEY_ADB_ENABLED, 0) != 0;
        boolean wifi = Settings.Global.getInt(cr, KEY_ADB_WIFI_ENABLED, 0) != 0;
        boolean dev = Settings.Global.getInt(cr, KEY_DEV_SETTINGS_ENABLED, 0) != 0;
        return new State(adb, wifi, dev);
    }

    /** 读取 DualInit v5.9+ 暴露的 /dev/.dualstate 标记（"bank" 或 null）。 */
    public static String readDualState() {
        String s = readSmallFile(DUALSTATE_FILE);
        return (s != null && !s.isEmpty()) ? s : null;
    }

    public static boolean hasSuBinary() {
        return new File("/system/bin/su").exists()
                || new File("/sbin/su").exists()
                || new File("/debug_ramdisk/su").exists();
    }

    private static File snapFile(Context ctx) {
        Context dp = ctx.createDeviceProtectedStorageContext();
        return new File(dp.getFilesDir(), SNAP_FILE);
    }

    public static boolean hasSnapshot(Context ctx) {
        File f = snapFile(ctx);
        return f.exists() && f.length() > 0;
    }

    /** 切银行模式前调用：保存快照（仅当尚未保存且有任一开关开启时），随后真实关闭全部三项。 */
    public static boolean disableForBankMode(Context ctx, SuRunner suRunner) {
        State cur = readState(ctx);
        if (cur.anyEnabled() && !hasSnapshot(ctx)) {
            writeSnapshot(ctx, cur);
        }
        if (!cur.anyEnabled()) {
            return true;
        }
        boolean ok = writeAll(ctx, false, false, false, suRunner);
        return ok && !readState(ctx).anyEnabled();
    }

    /** 回到工作模式后调用：仅当存在快照时按原值恢复并清理快照。 */
    public static boolean restoreForWorkMode(Context ctx, SuRunner suRunner) {
        State snap = readSnapshot(ctx);
        if (snap == null) {
            return false;
        }
        boolean dev = snap.devSettingsEnabled;
        boolean adb = snap.adbEnabled;
        boolean wifi = snap.adbWifiEnabled;
        if (!dev && !adb && !wifi) {
            deleteSnapshot(ctx);
            return false;
        }
        boolean ok = writeAll(ctx, dev, adb, wifi, suRunner);
        if (ok && readState(ctx).anyEnabled()) {
            deleteSnapshot(ctx);
            return true;
        }
        return false;
    }

    /** 手动恢复工作态 ADB：有快照按快照恢复，无快照默认开启开发者选项 + USB 调试。 */
    public static boolean restoreManually(Context ctx, SuRunner suRunner) {
        if (hasSnapshot(ctx)) {
            return restoreForWorkMode(ctx, suRunner);
        }
        boolean ok = writeAll(ctx, true, true, false, suRunner);
        return ok && readState(ctx).anyEnabled();
    }

    public static String serializeSnapshot(State st) {
        return "dev=" + (st.devSettingsEnabled ? "1" : "0")
                + "\nadb=" + (st.adbEnabled ? "1" : "0")
                + "\nwifi=" + (st.adbWifiEnabled ? "1" : "0") + "\n";
    }

    public static State parseSnapshot(String text) {
        if (text == null || text.trim().isEmpty()) return null;
        boolean dev = false;
        boolean adb = false;
        boolean wifi = false;
        boolean matched = false;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("dev=")) {
                dev = "1".equals(line.substring(4).trim());
                matched = true;
            } else if (line.startsWith("adb=")) {
                adb = "1".equals(line.substring(4).trim());
                matched = true;
            } else if (line.startsWith("wifi=")) {
                wifi = "1".equals(line.substring(5).trim());
                matched = true;
            }
        }
        return matched ? new State(adb, wifi, dev) : null;
    }

    private static void writeSnapshot(Context ctx, State st) {
        synchronized (IO_LOCK) {
            File target = snapFile(ctx);
            File parent = target.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            File tmp = new File(parent, ".adb_restore.tmp");
            try (FileWriter w = new FileWriter(tmp)) {
                w.write(serializeSnapshot(st));
                w.flush();
            } catch (IOException ignored) {
                return;
            }
            tmp.renameTo(target);
        }
    }

    private static State readSnapshot(Context ctx) {
        synchronized (IO_LOCK) {
            return parseSnapshot(readSmallFile(snapFile(ctx)));
        }
    }

    private static void deleteSnapshot(Context ctx) {
        synchronized (IO_LOCK) {
            File f = snapFile(ctx);
            if (f.exists()) {
                f.delete();
            }
        }
    }

    private static boolean writeAll(Context ctx, boolean dev, boolean adb, boolean wifi, SuRunner suRunner) {
        ContentResolver cr = ctx.getContentResolver();
        try {
            if (dev || adb || wifi) {
                Settings.Global.putInt(cr, KEY_DEV_SETTINGS_ENABLED, dev ? 1 : 0);
                Settings.Global.putInt(cr, KEY_ADB_ENABLED, adb ? 1 : 0);
                Settings.Global.putInt(cr, KEY_ADB_WIFI_ENABLED, wifi ? 1 : 0);
            } else {
                Settings.Global.putInt(cr, KEY_ADB_WIFI_ENABLED, 0);
                Settings.Global.putInt(cr, KEY_ADB_ENABLED, 0);
                Settings.Global.putInt(cr, KEY_DEV_SETTINGS_ENABLED, 0);
            }
            return true;
        } catch (SecurityException se) {
            if (suRunner == null) return false;
            String cmd;
            if (dev || adb || wifi) {
                cmd = "settings put global " + KEY_DEV_SETTINGS_ENABLED + " " + (dev ? 1 : 0) + " && "
                        + "settings put global " + KEY_ADB_ENABLED + " " + (adb ? 1 : 0) + " && "
                        + "settings put global " + KEY_ADB_WIFI_ENABLED + " " + (wifi ? 1 : 0) + " && echo OK";
            } else {
                cmd = "settings put global " + KEY_ADB_WIFI_ENABLED + " 0 && "
                        + "settings put global " + KEY_ADB_ENABLED + " 0 && "
                        + "settings put global " + KEY_DEV_SETTINGS_ENABLED + " 0 && echo OK";
            }
            String out = suRunner.run(cmd);
            return out != null && out.contains("OK");
        } catch (Throwable t) {
            return false;
        }
    }

    /** 供 BootRestoreReceiver 使用的独立 su 执行器。 */
    public static String execSu(String cmd) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec("su");
            OutputStream os = p.getOutputStream();
            os.write((cmd + "\nexit\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.close();
            final StringBuilder sb = new StringBuilder();
            final Process proc = p;
            Thread drainer = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (sb.length() < 2048) sb.append(line).append('\n');
                    }
                } catch (Throwable ignored) {
                }
            }, "BankMode-boot-su");
            drainer.setDaemon(true);
            drainer.start();
            if (!p.waitFor(6, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            try {
                drainer.join(300);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return sb.toString();
        } catch (Throwable t) {
            if (p != null) {
                try { p.destroyForcibly(); } catch (Throwable ignored) { }
            }
            return null;
        }
    }

    public static boolean hasSuRoot() {
        String id = execSu("id");
        return id != null && id.contains("uid=0");
    }

    private static String readSmallFile(File f) {
        if (f == null || !f.exists()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[256];
            int n;
            while ((n = in.read(buf)) > 0 && baos.size() < 4096) {
                baos.write(buf, 0, n);
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return null;
        }
    }
}
