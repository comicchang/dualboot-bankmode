package com.ooxxcc.bankmode;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ImageSpan;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.ooxxcc.evaui.EvaTelemetryViews.AlertPlateView;
import com.ooxxcc.evaui.EvaTelemetryViews.MagiTriadView;
import com.ooxxcc.evaui.EvaTelemetryViews.SevenSegmentView;
import com.ooxxcc.evaui.EvaTelemetryViews.TerminalLogView;
import com.ooxxcc.evaui.EvaUi;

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
 * BankMode — DualInit 双态启动伴侣控制应用（工作模式 Root ↔ 银行模式纯净原厂态）。
 *
 * 通过应用专属 FUSE 目录 + Direct-Boot 目录原子双写 mode 标志（"root" / "bank"），
 * 供 DualInit 早期启动阶段分流；无需修改分区、无需 SHA 校验，银行态无 Root 也可直接切回工作态。
 */
public class MainActivity extends Activity {

    private static final Object FLAG_IO_LOCK = new Object();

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

    private EvaUi ui;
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
    private TerminalLogView logView;
    private MagiTriadView triadView;
    private SevenSegmentView slotSeg;
    private AlertPlateView modePlate;
    private Button flagRootBtn, flagBankBtn;
    private Dialog postWriteDialog;
    private String lastStatusLog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ui = EvaUi.of(this);
        BG = ui.bg;
        CARD = ui.card;
        INSET = ui.surface;
        STROKE = ui.border;
        TEXT = ui.text;
        MUTED = ui.muted;
        ACCENT = ui.accent;
        GREEN = ui.green;
        AMBER = ui.yellow;
        RED = ui.red;
        BLUE = ui.blue;
        ui.applyWindow(this);

        Context dp = createDeviceProtectedStorageContext();
        flagFile = new File(dp.getFilesDir(), "mode");
        autoBankFile = new File(dp.getFilesDir(), "auto_bank_pkg");
        // v5.7: fork polls the FUSE external path; may be null until FUSE mounts.
        File ext = getExternalFilesDir(null);
        flagFileExt = ext == null ? null : new File(ext, "mode");

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(BG);
        outer.setFitsSystemWindows(true);
        outer.addView(ui.hazardBar(5));

        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        pad.setPadding(dp(14), dp(12), dp(14), dp(24));
        pad.setBackgroundColor(BG);

        // ------------------------------------------------ MAGI masthead
        LinearLayout telemetryRow = new LinearLayout(this);
        telemetryRow.setOrientation(LinearLayout.HORIZONTAL);
        telemetryRow.setGravity(Gravity.CENTER_VERTICAL);
        telemetryRow.addView(ui.mono("MAGI-07 // DUAL.BOOT", 10f, ACCENT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView themeBtn = ui.chip(EvaUi.themeModeLabel(this), INSET, TEXT, ui.borderBright);
        themeBtn.setOnClickListener(v -> {
            EvaUi.cycleThemeMode(this);
            recreate();
        });
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.rightMargin = dp(6);
        telemetryRow.addView(themeBtn, tlp);

        TextView refresh = ui.chip("SYNC", ui.accentSoft, ACCENT, ACCENT);
        refresh.setOnClickListener(v -> new Thread(this::refreshStatus).start());
        telemetryRow.addView(refresh);
        pad.addView(telemetryRow, ui.lpMatchWrap(0, 10));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        View rail = new View(this);
        rail.setBackgroundColor(ACCENT);
        LinearLayout.LayoutParams railLp = new LinearLayout.LayoutParams(dp(3), dp(36));
        railLp.rightMargin = dp(10);
        header.addView(rail, railLp);

        LinearLayout hText = new LinearLayout(this);
        hText.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        hText.setLayoutParams(hlp);
        TextView title = ui.text("BANKMODE", 23, TEXT, true);
        if (Build.VERSION.SDK_INT >= 21) title.setLetterSpacing(0.08f);
        TextView sub = ui.mono("NERV DUAL-INIT CONTROLLER // 工作态 Root ↔ 银行纯净态", 10f, MUTED, false);
        sub.setPadding(0, dp(2), 0, 0);
        hText.addView(title);
        hText.addView(sub);
        header.addView(hText);
        pad.addView(header, ui.lpMatchWrap(0, 10));

        LinearLayout ruleBar = new LinearLayout(this);
        ruleBar.setOrientation(LinearLayout.HORIZONTAL);
        View ruleA = new View(this);
        ruleA.setBackgroundColor(ACCENT);
        ruleBar.addView(ruleA, new LinearLayout.LayoutParams(dp(56), dp(2)));
        View ruleB = new View(this);
        ruleB.setBackgroundColor(ui.border);
        LinearLayout.LayoutParams rblp = new LinearLayout.LayoutParams(0, Math.max(1, dp(1)), 1f);
        rblp.gravity = Gravity.BOTTOM;
        ruleBar.addView(ruleB, rblp);
        pad.addView(ruleBar, ui.lpMatchWrap(0, 4));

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

        // ------------------------------------------------ MAGI-07 安全三检面板
        LinearLayout triadCard = card();
        triadCard.addView(eyebrow("MAGI-07 启动前安全三检", AMBER));
        modePlate = ui.alertPlate("EMERGENCY // DUALBOOT ISOLATION", true);
        modePlate.setPlateSubtitle("BANK MODE = ZERO ROOT · ZERO PATCH // 银行态隔离");
        triadCard.addView(modePlate, cardLp());

        triadView = ui.magiTriad(
                new String[]{"ROOT.SU", "BOOTCTL", "SLOT.SYNC"},
                new int[]{MagiTriadView.STATE_OFFLINE, MagiTriadView.STATE_OFFLINE, MagiTriadView.STATE_OFFLINE},
                "CHECK");
        triadCard.addView(triadView, cardLp());

        LinearLayout slotRow = new LinearLayout(this);
        slotRow.setOrientation(LinearLayout.HORIZONTAL);
        slotRow.setGravity(Gravity.CENTER_VERTICAL);
        slotRow.setPadding(dp(6), dp(6), dp(6), dp(4));
        slotRow.addView(text("ACTIVE SLOT // 当前槽位", 9.5f, MUTED, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        slotSeg = ui.sevenSegment(1, "A");
        slotSeg.setColor(GREEN);
        slotRow.addView(slotSeg, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        triadCard.addView(slotRow);
        pad.addView(triadCard, cardLp());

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
        shizukuBtn.setOnClickListener(v -> new Thread(() -> rebootViaBestChannel(null)).start());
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

        rootBtn.setOnClickListener(v -> new Thread(() -> writeFlag("root", true)).start());
        bankBtn.setOnClickListener(v -> new Thread(() -> writeFlag("bank", true)).start());

        // ------------------------------------------------ log card
        LinearLayout logCard = card();
        logCard.addView(eyebrow("运行日志", MUTED));
        logView = ui.terminalLog(9);
        logView.setLines(new java.util.ArrayList<>(java.util.Collections.singletonList("// 等待初始化…")));
        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(96));
        logLp.topMargin = dp(8);
        logCard.addView(logView, logLp);
        pad.addView(logCard, cardLp());

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.addView(pad);
        outer.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(outer);

        new Thread(this::refreshStatus).start();

        // 外部 Intent 传入的 flag 必须经用户显式确认后再写入，且消费后移除 extra 防止 recreate 重放
        if (getIntent() != null) {
            final String extra = getIntent().getStringExtra("flag");
            if ("root".equals(extra) || "bank".equals(extra)) {
                getIntent().removeExtra("flag");
                String label = "root".equals(extra) ? "工作模式 (Root)" : "银行模式 (纯净原厂态)";
                ui.showConfirmDialog(
                        this,
                        "EXT.FLAG",
                        "确认切换下次启动模式",
                        "收到外部切换请求，是否将下次启动模式设为「" + label + "」？",
                        "EXECUTE // 确认写入",
                        false,
                        () -> {
                            log("用户已确认外部切换请求: flag=" + extra);
                            new Thread(() -> writeFlag(extra, true)).start();
                        });
            }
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
        b.setTextColor(TEXT);
        b.setGravity(Gravity.CENTER);
        b.setPadding(0, dp(10), 0, dp(10));
        b.setBackground(ui.chamfer(INSET, ui.borderBright, ui.p.cutDp));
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
            ui.showChoiceDialog(
                    this,
                    "AUTO.BANK",
                    "选择开机自动进入的银行 App",
                    "选定后自动写入银行模式标记并重启，开机一次性直达目标应用",
                    labels,
                    -1,
                    which -> new Thread(() -> runAutoBankSwitch(pkgs[which])).start());
        } catch (Throwable t) {
            log("!! 选择器失败: " + t.getMessage());
        }
    }

    /** 顺序写自动过银行标记 + 同步写 bank 标志（写成功才重启），杜绝先重启后写标志竞态。 */
    private void runAutoBankSwitch(String pkg) {
        synchronized (FLAG_IO_LOCK) {
            try {
                File tmp = new File(autoBankFile.getParentFile(), ".auto_bank.tmp");
                try (FileWriter w = new FileWriter(tmp)) {
                    w.write(pkg);
                    w.flush();
                }
                if (!tmp.renameTo(autoBankFile)) {
                    throw new IOException("rename 失败");
                }
                log("自动过银行标记已写入: " + pkg);
            } catch (IOException e) {
                log("!! 写入自动过银行标记失败: " + e.getMessage());
                toast("写入自动过银行标记失败，已中止重启");
                return;
            }
        }
        // 在同一工作线程内同步落盘 bank 标志，确保标志落盘成功后再发起重启
        if (!writeFlag("bank", false)) {
            log("!! 银行模式标志写入失败，已中止重启以避免进入错误模式");
            toast("银行模式标志写入失败，已中止重启");
            return;
        }
        log("银行模式标志已落盘，正在通过可用通道重启…");
        rebootViaBestChannel(null);
    }

    /**
     * 统一重启通道（三处重启入口共用）：su → Shizuku → 诚实提示手动长按电源键。
     * cmd 触发文件仅作兼容附写，不向用户承诺其会触发自动重启。
     */
    private void rebootViaBestChannel(Runnable onFallbackManual) {
        writeTriggerFile("reboot");
        String id = su("id");
        if (id != null && id.contains("uid=0")) {
            log("su 可用，通过 su 下发重启");
            su("reboot");
            toast("已通过 su 下发重启");
            return;
        }
        Context app = getApplicationContext();
        if (ShizukuHelper.isServiceUp(app, 4000)) {
            ShizukuHelper.setPermissionPrompt(() -> toast("请在 Shizuku 授权弹窗点「允许」"));
            if (!ShizukuHelper.isAuthorized()) {
                log("Shizuku 服务在，未授权本应用——发起 requestPermission");
                ShizukuHelper.attach(app);
                if (!ShizukuHelper.requestPermission(16777)) {
                    log("!! requestPermission 发起失败");
                    toast("无法发起授权请求，请到 Shizuku 允许 BankMode 或长按电源键手动重启");
                    if (onFallbackManual != null) onFallbackManual.run();
                    return;
                }
                if (!waitAuthorized(20000)) {
                    log("!! 等待 Shizuku 授权超时（20s）");
                    toast("授权未完成：请到 Shizuku 允许 BankMode 或长按电源键手动重启");
                    if (onFallbackManual != null) onFallbackManual.run();
                    return;
                }
                log("Shizuku 授权完成");
            }
            int code = ShizukuHelper.execReboot(app);
            if (code == ShizukuHelper.OK) {
                toast("已通过 Shizuku 下发重启");
                return;
            }
            log("!! Shizuku 重启失败 (code=" + code + ")");
            toast("Shizuku 重启失败 (code=" + code + ")，请长按电源键手动重启");
            if (onFallbackManual != null) onFallbackManual.run();
            return;
        }
        log("su 与 Shizuku 均不可用，需手动长按电源键重启");
        toast("无法自动重启（无 su / Shizuku）：标志已写好，请长按电源键手动重启");
        if (onFallbackManual != null) onFallbackManual.run();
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
            String pkg = readSmallFile(autoBankFile);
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
        box.setBackground(ui.chamfer(CARD, ACCENT, ui.p.cutDp, true, 0));
        box.addView(ui.hazardBar(4));
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(16), dp(20), dp(18));
        box.addView(body);
        frame.addView(box);

        body.addView(ui.mono("FLAG COMMITTED // NEXT BOOT", 10f, ACCENT, true));
        String modeName = "root".equals(value) ? "工作模式" : "银行模式";
        TextView headT = ui.text("已排队：" + modeName, 18, TEXT, true);
        headT.setPadding(0, dp(4), 0, 0);
        body.addView(headT);

        final TextView msg = text("当前模式不变，重启后自动进入目标模式", 13, MUTED, false);
        msg.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(10);
        body.addView(msg, mlp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(20);
        body.addView(row, rlp);

        TextView later = ui.chip("LATER // 稍后", INSET, MUTED, ui.border);
        later.setOnClickListener(x -> dialog.dismiss());
        row.addView(later);

        TextView go = ui.chip("REBOOT // 立即重启", ACCENT, ui.textOnAccent, ACCENT);
        go.setOnClickListener(x -> {
            msg.setText("正在尝试通过 su / Shizuku 重启…");
            go.setText("重启中…");
            go.setEnabled(false);
            go.setAlpha(0.5f);
            new Thread(() -> rebootViaBestChannel(() -> runOnUiThread(() -> {
                if (postWriteDialog == dialog && dialog.isShowing()) {
                    msg.setText("无可用自动重启通道——请长按电源键手动重启");
                    go.setText("重试重启");
                    go.setEnabled(true);
                    go.setAlpha(1f);
                }
            }))).start();
        });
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

            // MAGI-07 安全三检面板联动
            if (triadView != null) {
                triadView.setNode(0, "ROOT.SU", hasRoot
                        ? MagiTriadView.STATE_ONLINE
                        : (suPresent ? MagiTriadView.STATE_DEGRADED : MagiTriadView.STATE_OFFLINE));
                triadView.setNode(1, "BOOTCTL", (hasRoot || suPresent)
                        ? MagiTriadView.STATE_ONLINE : MagiTriadView.STATE_DEGRADED);
                triadView.setNode(2, "SLOT.SYNC", slotTrim.isEmpty()
                        ? MagiTriadView.STATE_DEGRADED : MagiTriadView.STATE_ONLINE);
                triadView.setConsensus(hasRoot ? "ROOT" : "CLEAN");
                if (slotSeg != null) {
                    char slotChar = 'A';
                    if (slotTrim.contains("_b")) slotChar = 'B';
                    else if (slotTrim.contains("_a")) slotChar = 'A';
                    slotSeg.setValue(String.valueOf(slotChar));
                }
            }
            if (modePlate != null) {
                if (hasRoot || suPresent) {
                    modePlate.setPlateTitle("DUALBOOT ACTIVE // 双态已启用");
                    modePlate.setPlateSubtitle("ROOT MODE · WRITE FLAG ONLY // 工作态可写标志");
                } else {
                    modePlate.setPlateTitle("EMERGENCY // DUALBOOT ISOLATION");
                    modePlate.setPlateSubtitle("BANK MODE = ZERO ROOT · ZERO PATCH // 银行态隔离");
                }
            }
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

    private static String readSmallFile(File f) {
        if (f == null || !f.exists()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[256];
            int n;
            while ((n = in.read(buf)) > 0 && baos.size() < 4096) {
                baos.write(buf, 0, n);
            }
            String s = new String(baos.toByteArray(), StandardCharsets.UTF_8).trim();
            return s.isEmpty() ? null : s;
        } catch (IOException e) {
            return null;
        }
    }

    private String flagValue() {
        // 优先读 FUSE 外部路径（与 fork FLAG_PRIMARY 对齐），再回退 DE 路径（FLAG_LEGACY）
        String extVal = readSmallFile(flagFileExt);
        if ("root".equals(extVal) || "bank".equals(extVal)) {
            return extVal;
        }
        String deVal = readSmallFile(flagFile);
        if ("root".equals(deVal) || "bank".equals(deVal)) {
            return deVal;
        }
        return null;
    }

    private boolean writeFlag(String value, boolean showDialog) {
        boolean extOk = false;
        boolean deOk = false;
        synchronized (FLAG_IO_LOCK) {
            if (flagFileExt != null) {
                try {
                    File tmp = new File(flagFileExt.getParentFile(), ".mode.tmp");
                    try (FileWriter w = new FileWriter(tmp)) {
                        w.write(value);
                        w.flush();
                    }
                    if (!tmp.renameTo(flagFileExt)) {
                        throw new IOException("rename 失败");
                    }
                    extOk = true;
                } catch (IOException e) {
                    log("!! 外部标志写入失败: " + e.getMessage());
                }
            }
            try {
                File tmp = new File(flagFile.getParentFile(), ".mode.tmp");
                try (FileWriter w = new FileWriter(tmp)) {
                    w.write(value);
                    w.flush();
                }
                if (!tmp.renameTo(flagFile)) {
                    throw new IOException("rename 失败");
                }
                deOk = true;
            } catch (IOException e) {
                log("!! DE 标志写入失败: " + e.getMessage());
            }
        }
        boolean anyOk = extOk || deOk;
        if (anyOk) {
            String loc = (extOk && deOk) ? "外部+DE 双写" : (extOk ? "仅外部" : "仅 DE");
            log("标志已写入: " + value + " — 下次重启生效（" + loc + "）");
            if (showDialog) {
                runOnUiThread(() -> showPostWriteDialog(value));
            }
        } else {
            log("!! 外部与 DE 标志写入均失败");
        }
        new Thread(this::refreshStatus).start();
        return anyOk;
    }

    private boolean writeTriggerFile(String content) {
        synchronized (FLAG_IO_LOCK) {
            try {
                File ext = getExternalFilesDir(null);
                if (ext == null) {
                    return false;
                }
                File f = new File(ext, "cmd");
                File tmp = new File(f.getParentFile(), ".cmd.tmp");
                try (FileWriter w = new FileWriter(tmp)) {
                    w.write(content);
                    w.flush();
                }
                return tmp.renameTo(f);
            } catch (IOException e) {
                return false;
            }
        }
    }

    // ---------------------------------------------------------------- su I/O

    private synchronized String su(String cmd) {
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
                try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (sb.length() < 4096) {
                            sb.append(line).append('\n');
                        }
                    }
                } catch (Throwable ignored) {
                }
            }, "BankMode-su-drain");
            drainer.setDaemon(true);
            drainer.start();
            boolean finished = p.waitFor(10, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return null;
            }
            try {
                drainer.join(500);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return sb.toString();
        } catch (Throwable t) {
            if (p != null) {
                try {
                    p.destroyForcibly();
                } catch (Throwable ignored) {
                }
            }
            return null;
        }
    }

    private void log(String s) {
        runOnUiThread(() -> logView.append(s.replace("\n", " ")));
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
        LinearLayout c = ui.card();
        c.setPadding(dp(16), dp(12), dp(16), dp(12));
        return c;
    }

    private LinearLayout.LayoutParams cardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        return lp;
    }

    private LinearLayout eyebrow(String s, int dotColor) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        View dot = new View(this);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(4), dp(11));
        dlp.rightMargin = dp(7);
        dot.setLayoutParams(dlp);
        dot.setBackgroundColor(dotColor);
        row.addView(dot);
        TextView t = ui.mono(s, 10.5f, dotColor, true);
        row.addView(t);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        row.setLayoutParams(lp);
        return row;
    }

    private Drawable gradient(int from, int to, int radius) {
        return ui.chamfer(from, to, ui.p.cutDp);
    }

    /** ACTIVE mode side: dimmed + disabled; the other side: full color + bright stroke. */
    private void applyFlagBtnEmphasis(Button b, boolean active, int from, int to, int stroke) {
        if (b == null) return;
        b.setAlpha(active ? .45f : 1f);
        b.setEnabled(!active);
        b.setTextColor(active ? MUTED : ui.textOnAccent);
        b.setBackground(ui.chamfer(active ? INSET : from, active ? ui.border : stroke, ui.p.cutDp));
    }
}
