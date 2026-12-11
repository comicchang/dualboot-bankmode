package com.local.bankmode;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ImageSpan;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;

/**
 * BankMode — DualInit 双态启动伴侣控制应用（工作模式 Root ↔ 银行模式纯净原厂态）。
 *
 * 通过应用专属 FUSE 目录 + Direct-Boot 目录原子双写 mode 标志（"root" / "bank"），
 * 供 DualInit 早期启动阶段分流；无需修改分区、无需 SHA 校验，银行态无 Root 也可直接切回工作态。
 */
public class MainActivity extends Activity {

    /** Boot-time mode flag in device-protected storage; "root" or "bank", missing = bank. */
    private File flagFile;

    /**
     * v5.7 fork-side paths on FUSE external storage (no storage permission
     * needed — app-scoped Android/data): media_rw_data_file is allowed to
     * init in stock policy, keeping bank purity. mode is dual-written (the
     * fork keeps a FLAG_LEGACY read of the DE copy); cmd lives only here.
     */
    private File flagFileExt;

    /**
     * "自动过银行" marker in device-protected storage: contents = package name
     * of the bank app to auto-launch after the next boot (deleted after use).
     * Lives in the same DE directory the fork-side init service watches, so it
     * is readable pre-unlock; MainActivity is directBootAware.
     */
    private File autoBankFile;

    private HyperUi ui;
    // runtime palette (bound from HyperUi light/dark/system theme)
    private int BG;
    private int CARD;
    private int INSET;
    private int STROKE;
    private int TEXT;
    private int MUTED;
    private int ACCENT;
    private int GREEN;
    private int AMBER;
    private int RED;
    private int BLUE;

    private TextView statusHint;
    private TextView modeTitle;
    private View modeDot;
    private TextView summaryLine;
    private TextView rowBoot, rowBootVal, bootChip, queueBanner;
    private TextView logView;
    private Button flagRootBtn, flagBankBtn;
    private Dialog postWriteDialog;
    private String lastStatusLog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ui = HyperUi.of(this);
        BG = ui.bg;
        CARD = ui.card;
        INSET = ui.surface;
        STROKE = ui.divider;
        TEXT = ui.text;
        MUTED = ui.muted;
        ACCENT = ui.accent;
        GREEN = ui.green;
        AMBER = ui.amber;
        RED = ui.red;
        BLUE = ui.accent;
        ui.applyWindow(this);

        Context dp = createDeviceProtectedStorageContext();
        flagFile = new File(dp.getFilesDir(), "mode");
        autoBankFile = new File(dp.getFilesDir(), "auto_bank_pkg");
        // v5.7: fork polls the FUSE external path; may be null until FUSE mounts.
        File ext = getExternalFilesDir(null);
        flagFileExt = ext == null ? null : new File(ext, "mode");

        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        pad.setPadding(dp(20), dp(16), dp(20), dp(16));
        pad.setBackgroundColor(BG);

        // ------------------------------------------------ header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout hText = new LinearLayout(this);
        hText.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        hText.setLayoutParams(hlp);
        TextView title = text("BankMode", 26, TEXT, true);
        title.setLetterSpacing(0.02f);
        TextView sub = text("双态启动切换 · DualInit 伴侣应用", 12, MUTED, false);
        sub.setPadding(0, dp(2), 0, 0);
        hText.addView(title);
        hText.addView(sub);
        header.addView(hText);

        TextView themeBtn = ui.pill("主题：" + HyperUi.themeModeLabel(this), INSET, TEXT);
        themeBtn.setOnClickListener(v -> {
            HyperUi.cycleThemeMode(this);
            recreate();
        });
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.rightMargin = dp(6);
        header.addView(themeBtn, tlp);

        TextView refresh = ui.pill("刷新", ui.accentSoft, ACCENT);
        refresh.setOnClickListener(v -> new Thread(this::refreshStatus).start());
        header.addView(refresh);

        pad.addView(header);

        // ------------------------------------------------ 3-step quick guide
        LinearLayout guideCard = card();
        guideCard.addView(eyebrow("三步上手", ACCENT));
        TextView guideBody = text(
                "1. 手机先刷入 DualInit 双态 init_boot 镜像。\n"
                + "2. 在下方点「→ 银行模式」或「→ 工作模式」写入下次启动标记。\n"
                + "3. 点「立即重启」或长按电源键重启，开机自动进入目标模式。",
                12, MUTED, false);
        guideBody.setLineSpacing(dp(3), 1f);
        guideCard.addView(guideBody);
        pad.addView(guideCard, cardLp());

        // ------------------------------------------------ status card
        LinearLayout statusCard = card();
        statusCard.addView(eyebrow("当前模式", GREEN));
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRow.setGravity(Gravity.CENTER_VERTICAL);
        modeRow.setPadding(dp(14), dp(8), dp(14), dp(8));
        modeRow.setBackground(rounded(INSET, STROKE, 999));
        modeDot = new View(this);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(12), dp(12));
        dlp.rightMargin = dp(10);
        modeDot.setLayoutParams(dlp);
        modeDot.setBackground(rounded(GREEN, 0, 6));
        modeTitle = text("检测中…", 19, TEXT, true);
        modeRow.addView(modeDot);
        modeRow.addView(modeTitle);
        statusCard.addView(modeRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        statusHint = text("", 12, MUTED, false);
        statusHint.setPadding(dp(6), dp(8), dp(6), dp(4));
        statusCard.addView(statusHint);

        // next-boot row (derived from the flag) + 待生效 chip
        rowBoot = text("下次启动", 13, MUTED, false);
        rowBootVal = text("检测中…", 13, TEXT, true);
        rowBootVal.setGravity(Gravity.END);
        bootChip = text("待生效", 10, 0xFF0F1218, true);
        bootChip.setPadding(dp(8), dp(2), dp(8), dp(2));
        bootChip.setBackground(rounded(AMBER, 0, 999));
        bootChip.setVisibility(View.GONE);
        LinearLayout bootValBox = new LinearLayout(this);
        bootValBox.setOrientation(LinearLayout.HORIZONTAL);
        bootValBox.setGravity(Gravity.CENTER_VERTICAL);
        bootValBox.addView(rowBootVal);
        LinearLayout.LayoutParams bclp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bclp.leftMargin = dp(8);
        bootValBox.addView(bootChip, bclp);
        LinearLayout bootRow = new LinearLayout(this);
        bootRow.setOrientation(LinearLayout.HORIZONTAL);
        bootRow.setGravity(Gravity.CENTER_VERTICAL);
        bootRow.addView(rowBoot, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bootRow.addView(bootValBox);
        LinearLayout.LayoutParams brlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        brlp.topMargin = dp(6);
        bootRow.setLayoutParams(brlp);
        statusCard.addView(bootRow);

        pad.addView(statusCard, cardLp());

        // ------------------------------------------------ dual-mode flag card (primary)
        LinearLayout dualCard = card();
        dualCard.addView(eyebrow("双态镜像切换", ACCENT));
        queueBanner = text("", 12, AMBER, true);
        queueBanner.setPadding(dp(12), dp(8), dp(12), dp(8));
        queueBanner.setBackground(rounded(ui.accentSoft, AMBER, 12));
        queueBanner.setVisibility(View.GONE);
        LinearLayout.LayoutParams qblp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        qblp.bottomMargin = dp(10);
        dualCard.addView(queueBanner, qblp);
        TextView dSub = text("写入后下次重启生效", 11, MUTED, false);
        dSub.setPadding(0, 0, 0, dp(8));
        dualCard.addView(dSub);

        LinearLayout flagRow = new LinearLayout(this);
        flagRow.setOrientation(LinearLayout.HORIZONTAL);

        Button rootBtn = new Button(this);
        rootBtn.setText("→ 工作模式");
        rootBtn.setTextSize(14);
        rootBtn.setTypeface(Typeface.DEFAULT_BOLD);
        rootBtn.setAllCaps(false);
        rootBtn.setTextColor(Color.WHITE);
        rootBtn.setPadding(0, dp(10), 0, dp(10));
        rootBtn.setBackground(gradient(ACCENT, 0xFF3B6FE0, 18));
        LinearLayout.LayoutParams fRootLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        fRootLp.rightMargin = dp(8);
        flagRow.addView(rootBtn, fRootLp);

        Button bankBtn = new Button(this);
        bankBtn.setText("→ 银行模式");
        bankBtn.setTextSize(14);
        bankBtn.setTypeface(Typeface.DEFAULT_BOLD);
        bankBtn.setAllCaps(false);
        bankBtn.setTextColor(0xFF0F1218);
        bankBtn.setPadding(0, dp(10), 0, dp(10));
        bankBtn.setBackground(gradient(AMBER, 0xFFF59E0B, 18));
        LinearLayout.LayoutParams fBankLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        fBankLp.leftMargin = dp(8);
        flagRow.addView(bankBtn, fBankLp);

        flagRootBtn = rootBtn;
        flagBankBtn = bankBtn;

        dualCard.addView(flagRow);

        TextView switchHint = text("切换后当前模式不变，重启生效", 12, MUTED, false);
        switchHint.setGravity(Gravity.CENTER);
        switchHint.setPadding(0, dp(8), 0, 0);
        dualCard.addView(switchHint);
        pad.addView(dualCard, cardLp());

        // ------------------------------------------------ shizuku + auto-bank card
        LinearLayout extraCard = card();
        extraCard.addView(eyebrow("辅助通道", BLUE));

        Button shizukuBtn = iconButton("立即重启", "@drawable/ic_bank_lock");
        shizukuBtn.setOnClickListener(v -> new Thread(() -> {
            // 1) cmd trigger file: kept for forward compatibility, but v5.8 was
            //    measured on-device to NOT reboot (dm-late poll never consumed it;
            //    uptime stayed 3012s after writing). Do not rely on it.
            boolean cmdWritten = writeTriggerFile("reboot");
            if (cmdWritten) {
                log("重启触发文件已写入（注意：v5.8 实测不生效，不能依赖）");
            } else {
                log("!! 重启触发文件写入失败");
            }
            // 2) su available -> instant reboot
            String id = su("id");
            if (id != null && id.contains("uid=0")) {
                log("su 可用，走 su 重启通道加速");
                su("reboot");
                toast("已通过 su 下发重启");
                return;
            }
            // 3) Shizuku (service started externally via adb/wireless debug)
            Context app = getApplicationContext();
            if (ShizukuHelper.isServiceUp(app, 4000)) {
                ShizukuHelper.setPermissionPrompt(() -> toast("请在 Shizuku 授权弹窗点「允许」"));
                if (!ShizukuHelper.isAuthorized()) {
                    log("Shizuku 服务在，未授权本应用——发起 requestPermission（会弹授权框）");
                    ShizukuHelper.attach(app);
                    if (!ShizukuHelper.requestPermission(16777)) {
                        log("!! requestPermission 发起失败");
                        toast("无法发起授权请求，请到 Shizuku 应用「应用管理」手动允许 BankMode");
                        return;
                    }
                    if (!waitAuthorized(20000)) {
                        log("!! 等待授权超时（20s）");
                        toast("授权未完成：请到 Shizuku 应用「应用管理」允许 BankMode 后重试");
                        return;
                    }
                    log("授权完成");
                }
                int code = ShizukuHelper.execReboot(app);
                toast(code == ShizukuHelper.OK ? "已通过 Shizuku 下发重启"
                        : "Shizuku 重启失败 (code=" + code + ")，长按电源键手动重启");
                return;
            }
            // 4) neither su nor Shizuku: no verified reboot channel remains
            log("su 与 Shizuku 均不可用；cmd 轮询在 v5.8 已验证不生效");
            toast("无法自动重启：请长按电源键手动重启（flag 已写入，重启后生效）");
        }).start());
        extraCard.addView(shizukuBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));

        Button autoBankBtn = iconButton("自动过银行", "@drawable/ic_bank_rocket");
        autoBankBtn.setOnClickListener(v -> showAutoBankPicker());
        LinearLayout.LayoutParams ablp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        ablp.topMargin = dp(8);
        extraCard.addView(autoBankBtn, ablp);

        TextView extraHint = text("自动过银行：选定 app → 切银行模式 → 重启 → 开机自动进入该 app（一次性）",
                11, MUTED, false);
        extraHint.setPadding(0, dp(8), 0, 0);
        extraCard.addView(extraHint);
        pad.addView(extraCard, cardLp());

        summaryLine = text("检测中…", 10, MUTED, false);
        summaryLine.setGravity(Gravity.CENTER);
        summaryLine.setPadding(dp(4), 0, dp(4), 0);
        LinearLayout.LayoutParams sllp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sllp.topMargin = dp(2);
        pad.addView(summaryLine, sllp);

        rootBtn.setOnClickListener(v -> new Thread(() -> writeFlag("root")).start());
        bankBtn.setOnClickListener(v -> new Thread(() -> writeFlag("bank")).start());

        // ------------------------------------------------ log card
        LinearLayout logCard = card();
        logCard.addView(eyebrow("运行日志", MUTED));
        logView = text("", 11, TEXT, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setPadding(dp(12), dp(10), dp(12), dp(10));
        ScrollView logScroll = new ScrollView(this);
        logScroll.addView(logView, new ScrollView.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        logScroll.setBackground(rounded(INSET, STROKE, 10));
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(78));
        llp.topMargin = dp(8);
        logCard.addView(logScroll, llp);
        pad.addView(logCard, cardLp());

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.addView(pad);
        setContentView(scroll);

        new Thread(this::refreshStatus).start();

        String extra = getIntent() == null ? null : getIntent().getStringExtra("flag");
        if ("root".equals(extra) || "bank".equals(extra)) {
            log("收到指令: flag=" + extra);
            new Thread(() -> writeFlag(extra)).start();
        }

        // Boot-completed path (directBootAware): auto-launch the marked bank
        // app once, then delete the marker.
        new Thread(this::handleAutoBankOnBoot).start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        new Thread(this::refreshStatus).start();
    }

    @Override
    protected void onDestroy() {
        if (postWriteDialog != null && postWriteDialog.isShowing()) {
            postWriteDialog.dismiss();
        }
        postWriteDialog = null;
        super.onDestroy();
    }

    // ---------------------------------------------------------------- auto-bank + shizuku helpers

    /** Button with text + vector icon left of the label. */
    private Button iconButton(String label, String iconRes) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setGravity(Gravity.CENTER);
        b.setPadding(0, dp(10), 0, dp(10));
        b.setBackground(gradient(0xFF27408B, 0xFF1B2C57, 18));
        int id = getResources().getIdentifier(iconRes.substring(iconRes.indexOf('/') + 1),
                "drawable", getPackageName());
        if (id != 0) {
            android.graphics.drawable.Drawable d = getResources().getDrawable(id);
            d.setBounds(0, 0, dp(20), dp(20));
            // 图标+文字作为整体居中（ImageSpan 内联），避免图标死靠左
            SpannableString ss = new SpannableString("  " + label);
            ss.setSpan(new ImageSpan(d, ImageSpan.ALIGN_BOTTOM), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            b.setText(ss);
        } else {
            b.setText(label);
        }
        return b;
    }

    private void toast(String msg) {
        runOnUiThread(() -> android.widget.Toast.makeText(
                getApplicationContext(), msg, android.widget.Toast.LENGTH_SHORT).show());
    }

    /** Launcher-app picker for the auto-bank marker. */
    private void showAutoBankPicker() {
        try {
            PackageManager pm = getPackageManager();
            Intent probe = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            java.util.List<ResolveInfo> apps = pm.queryIntentActivities(
                    probe, PackageManager.MATCH_DEFAULT_ONLY);
            java.util.Map<String, String> uniq = new java.util.LinkedHashMap<>();
            for (ResolveInfo ri : apps) {
                String pkg = ri.activityInfo == null ? null : ri.activityInfo.packageName;
                if (pkg == null || getPackageName().equals(pkg)) {
                    continue;
                }
                if (!uniq.containsKey(pkg)) {
                    String label = String.valueOf(ri.loadLabel(pm));
                    uniq.put(pkg, label.isEmpty() ? pkg : label);
                }
            }
            // 银行/金融预置置顶（root 检测强拦截集 + 高频银行，其余按原序随后）
            java.util.Map<String, String> ordered = new java.util.LinkedHashMap<>();
            String[] pinned = {
                    "com.android.bankabc", "com.icbc", "cmb.pb", "com.chinamworld.bocmbci",
                    "com.cib.cibmb", "com.cgbchina.xpt", "com.ecitic.bank.mobile",
                    "com.webank.wemoney", "com.zhongan.ibank", "com.airstarbank.mobilebanking",
                    "hk.com.hsbc.hsbchkmobilebanking", "com.umetrip.android.msky.app"
            };
            for (String p : pinned) {
                if (uniq.containsKey(p)) {
                    ordered.put(p, uniq.remove(p));
                }
            }
            ordered.putAll(uniq);
            uniq = ordered;
            if (uniq.isEmpty()) {
                toast("未发现任何已安装应用");
                return;
            }
            final String[] pkgs = uniq.keySet().toArray(new String[0]);
            final String[] labels = new String[pkgs.length];
            for (int i = 0; i < pkgs.length; i++) {
                labels[i] = uniq.get(pkgs[i]) + "\n" + pkgs[i];
            }
            new AlertDialog.Builder(this)
                    .setTitle("选择开机自动进入的银行 app")
                    .setItems(labels, (dlg, which) -> new Thread(() ->
                            runAutoBankSwitch(pkgs[which])).start())
                    .setNegativeButton("取消", null)
                    .show();
        } catch (Throwable t) {
            log("!! 选择器失败: " + t.getMessage());
        }
    }

    /** Write marker, queue bank mode, reboot over the best available channel. */
    private void runAutoBankSwitch(String pkg) {
        try {
            File tmp = new File(autoBankFile.getParentFile(), ".auto_bank.tmp");
            java.io.FileWriter w = new java.io.FileWriter(tmp);
            w.write(pkg);
            w.flush();
            w.close();
            if (!tmp.renameTo(autoBankFile)) {
                throw new java.io.IOException("rename 失败");
            }
            log("自动过银行标记已写入: " + pkg);
        } catch (java.io.IOException e) {
            log("!! 写入自动过银行标记失败: " + e.getMessage());
            return;
        }
        new Thread(() -> writeFlag("bank")).start(); // queues bank profile + dialog banner
        log("正在重启以生效…");
        Context app = getApplicationContext();
        // 1) cmd trigger file first: works without root (fork-side poller)
        boolean cmdWritten = writeTriggerFile("reboot");
        // 2) su for instant reboot
        String id = su("id");
        if (id != null && id.contains("uid=0")) {
            su("reboot");
            toast("已通过 su 下发重启");
            return;
        }
        // 3) Shizuku (service started externally via adb/wireless debug)
        if (ShizukuHelper.isServiceUp(app, 3000)) {
            if (!ShizukuHelper.isAuthorized()) {
                ShizukuHelper.setPermissionPrompt(() -> toast("请在 Shizuku 授权弹窗点「允许」"));
                ShizukuHelper.attach(app);
                ShizukuHelper.requestPermission(16777);
                if (!waitAuthorized(20000)) {
                    toast("授权未完成：重启触发文件已写入，请到 Shizuku 允许 BankMode 或长按电源键手动重启");
                    return;
                }
            }
            int code = ShizukuHelper.execReboot(app);
            toast(code == ShizukuHelper.OK ? "已通过 Shizuku 下发重启"
                    : "Shizuku 重启失败 (code=" + code + ")，长按电源键手动重启");
        } else {
            log("su 与 Shizuku 均不可用；依赖 cmd 触发文件（fork 轮询）");
            toast(cmdWritten
                    ? "重启触发文件已写入；若 10 秒内未重启请长按电源键手动重启"
                    : "无法下发重启：请长按电源键手动重启");
        }
    }

    /** Poll ShizukuHelper.isAuthorized() until granted or timeout. */
    private static boolean waitAuthorized(long timeoutMs) {
        long deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs;
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (ShizukuHelper.isAuthorized()) {
                return true;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return ShizukuHelper.isAuthorized();
    }

    /** Pre-unlock auto-launch of the marked bank app; caller must be directBootAware. */
    private void handleAutoBankOnBoot() {
        try {
            if (autoBankFile == null || !autoBankFile.exists()) {
                return;
            }
            byte[] buf = new byte[256];
            java.io.FileInputStream in = new java.io.FileInputStream(autoBankFile);
            int n = in.read(buf);
            in.close();
            String pkg = n <= 0 ? null : new String(buf, 0, n, "UTF-8").trim();
            if (!autoBankFile.delete()) {
                log("!! 自动过银行标记删除失败，本计划仅执行一次");
            }
            if (pkg == null || pkg.isEmpty()) {
                return;
            }
            log("自动过银行: " + pkg);
            Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(launch);
            } else {
                log("!! 目标 app 无 launcher intent: " + pkg);
            }
        } catch (Throwable t) {
            log("!! 自动过银行失败: " + t.getMessage());
        }
    }

    // ---------------------------------------------------------------- post-write dialog

    /** Shown after a successful flag write (button or intent-extra path); can reboot directly. */
    private void showPostWriteDialog(String value) {
        if (isFinishing() || isDestroyed()) return;
        if (postWriteDialog != null && postWriteDialog.isShowing()) {
            postWriteDialog.dismiss();
        }
        final Dialog dialog = new Dialog(this);
        postWriteDialog = dialog;
        Window w = dialog.getWindow();
        w.requestFeature(Window.FEATURE_NO_TITLE);
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));

        FrameLayout frame = new FrameLayout(this);
        frame.setPadding(dp(20), 0, dp(20), 0);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(22), dp(22), dp(22));
        box.setBackground(rounded(CARD, STROKE, 20));
        frame.addView(box);

        box.addView(text("标志已写入", 18, TEXT, true));

        String modeName = "root".equals(value) ? "工作模式" : "银行模式";
        box.addView(text("已排队：" + modeName, 18, TEXT, true));

        final TextView msg = text("当前模式不变，即将重启生效", 14, MUTED, false);
        msg.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(14);
        box.addView(msg, mlp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(22);
        box.addView(row, rlp);

        TextView later = text("稍后", 15, MUTED, false);
        later.setPadding(dp(18), dp(10), dp(18), dp(10));
        later.setBackground(rounded(Color.TRANSPARENT, 0, 14));
        later.setOnClickListener(x -> dialog.dismiss());
        row.addView(later);

        TextView go = text("立即重启", 15, Color.WHITE, false);
        go.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        go.setPadding(dp(18), dp(10), dp(18), dp(10));
        go.setBackground(rounded(ACCENT, 0, 14));
        go.setOnClickListener(x -> new Thread(() -> {
            // 1) write trigger file: fork-side init service picks it up (works without root)
            boolean cmdWritten = writeTriggerFile("reboot");
            // 2) try direct su reboot (instant when root is available)
            String r = su("reboot");
            runOnUiThread(() -> {
                if (postWriteDialog != dialog || !dialog.isShowing()) return;
                msg.setText("正在重启…");
                go.setText("正在重启…");
                go.setEnabled(false);
                go.setAlpha(0.5f);
                if (cmdWritten) {
                    log("重启指令已发送…");
                } else {
                    log("!! 重启触发文件写入失败" + (r != null ? "（已通过 su 重启）" : "，请长按电源键手动重启"));
                }
            });
            // 3) still alive after 5s → trigger service missing (old image): manual fallback
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (postWriteDialog == dialog && dialog.isShowing()) {
                    msg.setText("重启较慢——请长按电源键手动重启");
                }
            }, 5000);
        }).start());
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        glp.leftMargin = dp(8);
        row.addView(go, glp);

        dialog.setContentView(frame);
        dialog.setCancelable(true);
        w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
        w.setDimAmount(0.6f);
        dialog.show();
    }

    // ---------------------------------------------------------------- status

    private void refreshStatus() {
        String id = su("id");
        boolean hasRoot = id != null && id.contains("uid=0");
        boolean suPresent = new File("/system/bin/su").exists() || new File("/sbin/su").exists();

        String mode, hint;
        int dotColor, hintColor;
        if (hasRoot) {
            mode = "工作模式（Root + 模块）";
            hint = "点下方「→ 银行模式」并重启即可进入纯净银行态";
            dotColor = GREEN; hintColor = MUTED;
        } else if (suPresent) {
            mode = "工作模式（未授权 su）";
            hint = "写标志无需 Root；如需一键自动重启，可在 Magisk 超级用户中允许 BankMode 或使用 Shizuku";
            dotColor = AMBER; hintColor = AMBER;
        } else {
            mode = "银行模式（纯净原厂态）";
            hint = "零 Root · 零 SELinux 补丁 · 切回工作态直接点上方「→ 工作模式」再重启";
            dotColor = BLUE; hintColor = MUTED;
        }

        String slot = hasRoot ? su("getprop ro.boot.slot_suffix") : null;
        String slotTrim = slot == null ? "" : slot.trim();
        String flag = flagValue();
        String summaryText = "通道: " + (hasRoot ? "su 已授权" : suPresent ? "su 未授权" : "无 Root（纯净态）")
                + (slotTrim.isEmpty() ? "" : " · 槽位 " + slotTrim)
                + " · 下次启动标志: " + (flag == null ? "bank(默认)" : flag);
        int summaryColor = hasRoot ? GREEN : MUTED;

        runOnUiThread(() -> {
            modeTitle.setText(mode);
            ((GradientDrawable) modeDot.getBackground()).setColor(dotColor);
            statusHint.setText(hint);
            statusHint.setTextColor(hintColor);
            summaryLine.setText(summaryText);
            summaryLine.setTextColor(summaryColor);
            boolean nextIsRoot = "root".equals(flag);
            String nextMode = nextIsRoot ? "工作模式" : "银行模式";
            String curMode = (hasRoot || suPresent) ? "工作模式" : "银行模式";
            boolean pending = !nextMode.equals(curMode);
            rowBootVal.setText(nextMode);
            rowBootVal.setTextColor(nextIsRoot ? GREEN : BLUE);
            bootChip.setVisibility(pending ? View.VISIBLE : View.GONE);
            queueBanner.setVisibility(pending ? View.VISIBLE : View.GONE);
            if (pending) {
                queueBanner.setText("已排队切换：下次重启进入 " + nextMode);
            }
            applyFlagBtnEmphasis(flagRootBtn, nextIsRoot, ACCENT, 0xFF3B6FE0, ACCENT);
            applyFlagBtnEmphasis(flagBankBtn, !nextIsRoot, AMBER, 0xFFF59E0B, AMBER);
        });

        String statusLine = hasRoot
                ? "就绪：当前为工作模式，点上方按钮即可随时切换。"
                : "就绪：当前为银行模式，点「→ 工作模式」并重启即可免电脑切回。";
        if (!statusLine.equals(lastStatusLog)) {
            lastStatusLog = statusLine;
            log(statusLine);
        }
    }

    // ---------------------------------------------------------------- mode flag

    private String flagValue() {
        if (!flagFile.exists()) return null;
        try (FileInputStream in = new FileInputStream(flagFile)) {
            byte[] buf = new byte[32];
            int n = in.read(buf);
            return n <= 0 ? null : new String(buf, 0, n, "UTF-8").trim();
        } catch (IOException e) {
            log("!! 读取标志失败: " + e.getMessage());
            return null;
        }
    }

    private void writeFlag(String value) {
        // v5.7: primary = FUSE external path (fork FLAG_PRIMARY); fallback and
        // legacy compatibility = DE copy (fork FLAG_LEGACY still reads it).
        boolean extOk = false;
        if (flagFileExt != null) {
            try {
                File tmp = new File(flagFileExt.getParentFile(), ".mode.tmp");
                FileWriter w = new FileWriter(tmp);
                w.write(value);
                w.flush();
                w.close();
                if (!tmp.renameTo(flagFileExt)) {
                    throw new IOException("rename 失败");
                }
                extOk = true;
            } catch (IOException e) {
                log("!! 外部标志写入失败（回退 DE）: " + e.getMessage());
            }
        }
        try {
            File tmp = new File(flagFile.getParentFile(), ".mode.tmp");
            FileWriter w = new FileWriter(tmp);
            w.write(value);
            w.flush();
            w.close();
            if (!tmp.renameTo(flagFile)) {
                throw new IOException("rename 失败");
            }
            log("标志已写入: " + value + " — 下次重启生效" + (extOk ? "（外部+DE 双写）" : "（DE）"));
            runOnUiThread(() -> showPostWriteDialog(value));
        } catch (IOException e) {
            if (!extOk) {
                log("!! 写入标志失败: " + e.getMessage());
            }
        }
        new Thread(this::refreshStatus).start();
    }

    /**
     * Atomic trigger write (same tmp+rename pattern as writeFlag); v5.7 fork
     * only polls the FUSE external "cmd" (CMD_PRIMARY), so we write just that.
     */
    private boolean writeTriggerFile(String content) {
        try {
            File ext = getExternalFilesDir(null);
            if (ext == null) {
                log("!! 外部存储未就绪（FUSE 未挂载），cmd 无法写入");
                return false;
            }
            File f = new File(ext, "cmd");
            File tmp = new File(f.getParentFile(), ".cmd.tmp");
            FileWriter w = new FileWriter(tmp);
            w.write(content);
            w.flush();
            w.close();
            if (!tmp.renameTo(f)) {
                throw new IOException("rename 失败");
            }
            return true;
        } catch (IOException e) {
            log("!! 写入重启触发失败: " + e.getMessage());
            return false;
        }
    }

    // ---------------------------------------------------------------- su I/O

    private synchronized String su(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec("su");
            OutputStream os = p.getOutputStream();
            os.write((cmd + "\nexit\n").getBytes("UTF-8"));
            os.flush();
            os.close();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line).append('\n');
            }
            r.close();
            p.waitFor();
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private void log(String s) {
        runOnUiThread(() -> logView.append(s + "\n"));
    }

    // ---------------------------------------------------------------- UI kit

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable rounded(int fill, int stroke, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(dp(radius));
        d.setColor(fill);
        if (stroke != 0) {
            d.setStroke(dp(1), stroke);
        }
        return d;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(20), dp(14), dp(20), dp(14));
        c.setBackground(rounded(CARD, STROKE, 24));
        return c;
    }

    private LinearLayout.LayoutParams cardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        return lp;
    }

    private LinearLayout eyebrow(String s, int dotColor) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        View dot = new View(this);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dlp.rightMargin = dp(8);
        dot.setLayoutParams(dlp);
        dot.setBackground(rounded(dotColor, 0, 4));
        row.addView(dot);
        TextView t = text(s, 12, MUTED, true);
        t.setAllCaps(true);
        t.setLetterSpacing(0.04f);
        row.addView(t);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        row.setLayoutParams(lp);
        return row;
    }

    private GradientDrawable gradient(int from, int to, int radius) {
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{from, to});
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(dp(radius));
        return d;
    }

    /** ACTIVE mode side: dimmed + disabled; the other side: full color + 2dp stroke. */
    private void applyFlagBtnEmphasis(Button b, boolean active, int from, int to, int stroke) {
        if (b == null) return;
        b.setAlpha(active ? .45f : 1f);
        b.setEnabled(!active);
        GradientDrawable g = gradient(from, to, 18);
        if (!active) {
            g.setStroke(dp(2), stroke);
        }
        b.setBackground(g);
    }

    private LinearLayout kvRow(TextView k, TextView v) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(k, klp);
        v.setGravity(Gravity.END);
        row.addView(v);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        row.setLayoutParams(lp);
        return row;
    }

    private TextView chip(String s) {
        TextView t = text(s, 11, MUTED, false);
        t.setTypeface(Typeface.MONOSPACE);
        t.setPadding(dp(12), dp(8), dp(12), dp(8));
        t.setBackground(rounded(INSET, 0, 10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        t.setLayoutParams(lp);
        return t;
    }

    private StateListDrawable buttonBg() {
        StateListDrawable sd = new StateListDrawable();
        sd.addState(new int[]{-android.R.attr.state_enabled}, rounded(0xFF2A3140, 0, 16));
        sd.addState(new int[]{android.R.attr.state_pressed}, rounded(0xFF3B75E0, 0, 16));
        sd.addState(new int[]{}, rounded(ACCENT, 0, 16));
        return sd;
    }
}
