package com.simtool.manager;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.simtool.manager.vowifi.CallRecorder;
import com.simtool.manager.vowifi.IkeV2Client;
import com.simtool.manager.vowifi.ImsCallSession;
import com.simtool.manager.vowifi.SimAuthClient;
import com.simtool.manager.vowifi.SmsStore;
import com.simtool.manager.vowifi.VoWiFiService;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import rikka.shizuku.Shizuku;

/**
 * Main UI styled in Apple iOS / SIMHub inset-grouped aesthetic:
 * - Tab 0: Wi-Fi Calling SMS (Hero card + iMessage bubbles)
 * - Tab 1: Wi-Fi Calling Voice (iOS Dialpad + Active/Incoming Call)
 * - Tab 2: SIM & IMS Status Overview
 * - Tab 3: Quick System & Root Settings (iOS Settings rows)
 * - Tab 4: ePDG & IMS Diagnostics
 */
public class MainActivity extends Activity {

    private static final int REQ_PHONE_STATE = 1001;
    private static final int REQ_RECORD_AUDIO = 1002;
    private static final int TAB_SMS = 0;
    private static final int TAB_CALL = 1;
    private static final int TAB_STATUS = 2;
    private static final int TAB_SETTINGS = 3;
    private static final int TAB_DIAG = 4;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final List<ImageView> tabIcons = new ArrayList<>();
    private final List<TextView> tabLabels = new ArrayList<>();

    private LinearLayout incomingBannerContainer;
    private LinearLayout contentContainer;
    private TextView topStatusPill;
    private TextView largeTitleView;
    private TextView headerStatusView;
    private TextView refreshActionView;
    private TextView copyActionView;

    private int currentTab = TAB_SMS;
    private int selectedSimPos = 0;
    private boolean userSelectedSim = false;
    private SimInfoRepository.DeviceSnapshot snapshot = new SimInfoRepository.DeviceSnapshot();
    private String lastEpdgResult = "点击上方按钮解析当前卡归属运营商 ePDG 域名";
    private String lastImsLog = "点击上方按钮抓取最新 60 行 IMS / VoWiFi 日志（需要 Root）";
    private String lastTunnelLog = "可直接调用本机卡槽 USIM（无需 OMAPI / 外置读卡器）发起 IKEv2 + EAP-AKA 握手，测试能否拉起 ePDG 隧道。";
    private String customEpdgText = "";
    private boolean tunnelRunning = false;
    private boolean smsLogExpanded = true;
    private String smscInputText = "";
    private String smsRecipientText = "";
    private String smsBodyText = "";
    private String dialNumberText = "";
    private boolean callDtmfExpanded = false;
    private String callDtmfSent = "";
    private Runnable pendingAudioAction = null;
    private ImsCallSession.State lastRenderedCallState = ImsCallSession.State.IDLE;

    private TextView smsStatusBadge;
    private TextView smsHeroNumberView;
    private TextView smsInfoView;
    private Button smsPrimaryActionBtn;
    private LinearLayout smsLogBox;
    private TextView smsLogView;
    private LinearLayout smsListContainer;
    private EditText smsSmscField;

    private TextView callDialDisplayView;
    private TextView callActiveStatusView;
    private TextView callActiveTimerView;
    private TextView callActiveMetaView;
    private TextView callActiveRecBadge;
    private Button callMuteBtn;
    private Button callSpeakerBtn;
    private MediaPlayer recordPlayer;
    private String playingRecordPath = "";

    private final Runnable callTicker = new Runnable() {
        @Override
        public void run() {
            ImsCallSession.State st = VoWiFiService.callState;
            if (st != ImsCallSession.State.IDLE && st != ImsCallSession.State.ENDED) {
                VoWiFiService.refreshCallStats();
                updateCallLiveViews();
                uiHandler.postDelayed(this, 1000L);
            }
        }
    };

    private final Shizuku.OnBinderReceivedListener shizukuBinderListener =
            () -> runOnUiThread(this::refreshSnapshot);
    private final Shizuku.OnBinderDeadListener shizukuDeadListener =
            () -> runOnUiThread(this::refreshSnapshot);
    private final Shizuku.OnRequestPermissionResultListener shizukuPermListener =
            (requestCode, grantResult) -> runOnUiThread(this::refreshSnapshot);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildRootLayout();
        Shizuku.addBinderReceivedListenerSticky(shizukuBinderListener);
        Shizuku.addBinderDeadListener(shizukuDeadListener);
        Shizuku.addRequestPermissionResultListener(shizukuPermListener);
        VoWiFiService.setUiListener(() -> runOnUiThread(() -> {
            updateTopStatusPill();
            updateIncomingBanner();
            updateSmsLiveViews();
            updateCallLiveViews();
        }));

        handleLaunchIntent(getIntent());
        List<String> reqPerms = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            reqPerms.add(Manifest.permission.READ_PHONE_STATE);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            reqPerms.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!reqPerms.isEmpty()) {
            requestPermissions(reqPerms.toArray(new String[0]), REQ_PHONE_STATE);
        }
        refreshSnapshot();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLaunchIntent(intent);
    }

    private void handleLaunchIntent(Intent intent) {
        if (intent != null && intent.hasExtra(VoWiFiService.EXTRA_OPEN_TAB)) {
            int tab = intent.getIntExtra(VoWiFiService.EXTRA_OPEN_TAB, TAB_SMS);
            if (tab >= TAB_SMS && tab <= TAB_DIAG) {
                switchTab(tab);
            }
        }
    }

    @Override
    protected void onDestroy() {
        Shizuku.removeBinderReceivedListener(shizukuBinderListener);
        Shizuku.removeBinderDeadListener(shizukuDeadListener);
        Shizuku.removeRequestPermissionResultListener(shizukuPermListener);
        stopRecordPlayer();
        uiHandler.removeCallbacks(callTicker);
        VoWiFiService.setUiListener(null);
        super.onDestroy();
        executor.shutdownNow();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PHONE_STATE) {
            refreshSnapshot();
        } else if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                Runnable action = pendingAudioAction;
                pendingAudioAction = null;
                if (action != null) action.run();
            } else {
                pendingAudioAction = null;
                Toast.makeText(this, "需要麦克风录音权限才能进行 Wi-Fi 语音通话", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void runWithAudioPermission(Runnable action) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            action.run();
        } else {
            pendingAudioAction = action;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
        }
    }

    private void buildRootLayout() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(getColor(R.color.bg_primary));
        root.setFitsSystemWindows(true);

        // iOS Top Navigation Bar + Large Title
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackgroundColor(getColor(R.color.bg_primary));
        int hPad = UiHelper.dp(this, 16);
        header.setPadding(hPad, UiHelper.dp(this, 10), hPad, UiHelper.dp(this, 6));

        LinearLayout navRow = new LinearLayout(this);
        navRow.setOrientation(LinearLayout.HORIZONTAL);
        navRow.setGravity(Gravity.CENTER_VERTICAL);

        topStatusPill = UiHelper.createBadge(this, "● 检测中", R.color.text_secondary);
        navRow.addView(topStatusPill);

        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1.0f));
        navRow.addView(spacer);

        copyActionView = new TextView(this);
        copyActionView.setText(R.string.action_copy);
        copyActionView.setTextColor(getColor(R.color.accent_blue));
        copyActionView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        copyActionView.setPadding(UiHelper.dp(this, 10), UiHelper.dp(this, 6), UiHelper.dp(this, 10), UiHelper.dp(this, 6));
        copyActionView.setOnClickListener(v -> {
            if (currentTab == TAB_SMS) {
                copyText(VoWiFiService.getLogText(), "已复制 Wi-Fi Calling 日志");
            } else {
                copyText(SimInfoRepository.formatSnapshotReport(snapshot), "已复制状态报告到剪贴板");
            }
        });
        navRow.addView(copyActionView);

        refreshActionView = new TextView(this);
        refreshActionView.setText(R.string.action_refresh);
        refreshActionView.setTextColor(getColor(R.color.accent_blue));
        refreshActionView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        refreshActionView.setTypeface(null, Typeface.BOLD);
        refreshActionView.setPadding(UiHelper.dp(this, 10), UiHelper.dp(this, 6), UiHelper.dp(this, 2), UiHelper.dp(this, 6));
        refreshActionView.setOnClickListener(v -> refreshSnapshot());
        navRow.addView(refreshActionView);
        header.addView(navRow);

        largeTitleView = new TextView(this);
        largeTitleView.setText(R.string.tab_sms);
        largeTitleView.setTextColor(getColor(R.color.text_primary));
        largeTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        largeTitleView.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams ltLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ltLp.topMargin = UiHelper.dp(this, 4);
        largeTitleView.setLayoutParams(ltLp);
        header.addView(largeTitleView);

        headerStatusView = new TextView(this);
        headerStatusView.setText("正在读取本机 SIM 与系统状态...");
        headerStatusView.setTextColor(getColor(R.color.text_secondary));
        headerStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams hsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hsLp.topMargin = UiHelper.dp(this, 2);
        headerStatusView.setLayoutParams(hsLp);
        header.addView(headerStatusView);

        root.addView(header);

        // Global incoming call floating banner (visible on any tab when ringing)
        incomingBannerContainer = new LinearLayout(this);
        incomingBannerContainer.setOrientation(LinearLayout.VERTICAL);
        incomingBannerContainer.setPadding(hPad, UiHelper.dp(this, 4), hPad, UiHelper.dp(this, 4));
        incomingBannerContainer.setVisibility(View.GONE);
        root.addView(incomingBannerContainer);

        // Main scrollable inset-grouped content
        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));
        scroll.setClipToPadding(false);
        contentContainer = new LinearLayout(this);
        contentContainer.setOrientation(LinearLayout.VERTICAL);
        contentContainer.setPadding(hPad, UiHelper.dp(this, 4), hPad, UiHelper.dp(this, 20));
        scroll.addView(contentContainer);
        root.addView(scroll);

        // iOS Bottom Tab Bar
        View topBorder = new View(this);
        topBorder.setBackgroundColor(getColor(R.color.bar_border));
        topBorder.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, UiHelper.dp(this, 0.5f))));
        root.addView(topBorder);

        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setBackgroundColor(getColor(R.color.bg_nav_bar));
        bottomBar.setPadding(0, UiHelper.dp(this, 6), 0, UiHelper.dp(this, 6));
        bottomBar.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        int[] iconRes = {
                R.drawable.ic_tab_sms,
                R.drawable.ic_tab_call,
                R.drawable.ic_tab_sim,
                R.drawable.ic_tab_settings,
                R.drawable.ic_tab_diag
        };
        int[] titleRes = {
                R.string.tab_sms,
                R.string.tab_call,
                R.string.tab_status,
                R.string.tab_settings,
                R.string.tab_diag
        };

        tabIcons.clear();
        tabLabels.clear();
        for (int i = 0; i < titleRes.length; i++) {
            final int idx = i;
            LinearLayout tabItem = new LinearLayout(this);
            tabItem.setOrientation(LinearLayout.VERTICAL);
            tabItem.setGravity(Gravity.CENTER);
            tabItem.setPadding(0, UiHelper.dp(this, 2), 0, UiHelper.dp(this, 2));
            tabItem.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
            tabItem.setOnClickListener(v -> switchTab(idx));

            ImageView iv = new ImageView(this);
            iv.setImageResource(iconRes[i]);
            int iconSz = UiHelper.dp(this, 22);
            iv.setLayoutParams(new LinearLayout.LayoutParams(iconSz, iconSz));

            TextView tv = new TextView(this);
            tv.setText(titleRes[i]);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            tv.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tLp.topMargin = UiHelper.dp(this, 2);
            tv.setLayoutParams(tLp);

            tabItem.addView(iv);
            tabItem.addView(tv);
            bottomBar.addView(tabItem);
            tabIcons.add(iv);
            tabLabels.add(tv);
        }
        root.addView(bottomBar);

        setContentView(root);
        updateTabStyles();
        updateTopStatusPill();
        updateIncomingBanner();
    }

    private void switchTab(int idx) {
        currentTab = idx;
        updateTabStyles();
        renderCurrentTab();
    }

    private void updateTabStyles() {
        int[] titleRes = {
                R.string.tab_sms,
                R.string.tab_call,
                R.string.tab_status,
                R.string.tab_settings,
                R.string.tab_diag
        };
        if (largeTitleView != null && currentTab >= 0 && currentTab < titleRes.length) {
            largeTitleView.setText(titleRes[currentTab]);
        }
        int activeColor = getColor(R.color.accent_blue);
        int inactiveColor = getColor(R.color.text_secondary);
        for (int i = 0; i < tabIcons.size(); i++) {
            boolean active = (i == currentTab);
            int c = active ? activeColor : inactiveColor;
            tabIcons.get(i).setColorFilter(c, PorterDuff.Mode.SRC_IN);
            tabLabels.get(i).setTextColor(c);
            tabLabels.get(i).setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
        }
    }

    private void updateTopStatusPill() {
        if (topStatusPill == null) return;
        String text;
        int colorRes;
        if (VoWiFiService.isOnline) {
            text = "● IMS 在线";
            colorRes = R.color.status_ok;
        } else if (VoWiFiService.isConnecting) {
            text = "● 连接中";
            colorRes = R.color.status_warn;
        } else if (snapshot.rootAvailable) {
            text = ShizukuShell.needsPermission() ? "● Root 就绪 · 点击授权 Shizuku" : "● Root 就绪";
            colorRes = R.color.accent_blue;
        } else if (!snapshot.shizukuIdentity.isEmpty()) {
            text = "● Shizuku (" + snapshot.shizukuIdentity + ")";
            colorRes = R.color.accent_blue;
        } else if (ShizukuShell.needsPermission()) {
            text = "● 点击授权 Shizuku";
            colorRes = R.color.status_warn;
        } else {
            text = "● 普通模式";
            colorRes = R.color.text_secondary;
        }
        topStatusPill.setOnClickListener(v -> {
            if (ShizukuShell.needsPermission()) {
                ShizukuShell.requestPermission();
            }
        });
        int color = getColor(colorRes);
        topStatusPill.setText(text);
        topStatusPill.setTextColor(color);
        topStatusPill.setBackground(UiHelper.roundedRect((color & 0x00FFFFFF) | 0x22000000, 99, 0, this));
    }

    private void refreshSnapshot() {
        if (refreshActionView != null) refreshActionView.setEnabled(false);
        headerStatusView.setText("正在刷新 SIM 与系统状态...");
        executor.execute(() -> {
            SimInfoRepository.DeviceSnapshot s;
            try {
                s = SimInfoRepository.collectSnapshot(getApplicationContext());
            } catch (Throwable t) {
                s = new SimInfoRepository.DeviceSnapshot();
                s.errorNote = t.getClass().getSimpleName() + ": " + t.getMessage();
            }
            SimInfoRepository.DeviceSnapshot snapshotResult = s;
            runOnUiThread(() -> {
                snapshot = snapshotResult;
                if (!userSelectedSim) {
                    for (int i = 0; i < snapshot.sims.size(); i++) {
                        String st = snapshot.sims.get(i).simState;
                        if (snapshot.sims.get(i).slotIndex >= 0
                                && ("LOADED".equalsIgnoreCase(st) || "READY".equalsIgnoreCase(st))) {
                            selectedSimPos = i;
                            break;
                        }
                    }
                }
                if (selectedSimPos >= snapshot.sims.size()) {
                    selectedSimPos = 0;
                }
                if (refreshActionView != null) refreshActionView.setEnabled(true);
                String status = (snapshotResult.rootAvailable ? "Root 已授权"
                        : !snapshotResult.shizukuIdentity.isEmpty()
                        ? "Shizuku 已授权 (" + snapshotResult.shizukuIdentity + ")" : "普通模式")
                        + " · SELinux " + snapshotResult.selinuxMode
                        + " · " + snapshotResult.deviceModel;
                if (!snapshotResult.errorNote.isEmpty()) {
                    status = snapshotResult.errorNote;
                }
                headerStatusView.setText(status);
                updateTopStatusPill();
                renderCurrentTab();
            });
        });
    }

    private void renderCurrentTab() {
        smsStatusBadge = null;
        smsHeroNumberView = null;
        smsInfoView = null;
        smsPrimaryActionBtn = null;
        smsLogBox = null;
        smsLogView = null;
        smsListContainer = null;
        smsSmscField = null;
        callDialDisplayView = null;
        callActiveStatusView = null;
        callActiveTimerView = null;
        callActiveMetaView = null;
        callActiveRecBadge = null;
        callMuteBtn = null;
        callSpeakerBtn = null;
        contentContainer.removeAllViews();
        if (currentTab == TAB_SMS) {
            renderSmsTab();
        } else if (currentTab == TAB_CALL) {
            renderCallTab();
        } else if (currentTab == TAB_STATUS) {
            renderStatusTab();
        } else if (currentTab == TAB_SETTINGS) {
            renderSettingsTab();
        } else {
            renderDiagTab();
        }
    }

    private void updateIncomingBanner() {
        if (incomingBannerContainer == null) return;
        if (VoWiFiService.callState != ImsCallSession.State.INCOMING || currentTab == TAB_CALL) {
            incomingBannerContainer.setVisibility(View.GONE);
            incomingBannerContainer.removeAllViews();
            return;
        }
        incomingBannerContainer.removeAllViews();
        LinearLayout card = UiHelper.createCard(this);
        card.setBackground(UiHelper.roundedRect(getColor(R.color.bg_card), 16, getColor(R.color.status_ok), this));
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView peer = new TextView(this);
        peer.setText("来电 · " + VoWiFiService.callPeer);
        peer.setTextColor(getColor(R.color.text_primary));
        peer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        peer.setTypeface(null, Typeface.BOLD);
        peer.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        top.addView(peer);
        top.addView(UiHelper.createBadge(this, "● Wi-Fi 来电", R.color.status_ok));
        card.addView(top);

        Button bDecline = UiHelper.createTintedButton(this, "拒接", R.color.status_err_soft, R.color.status_err);
        bDecline.setOnClickListener(v -> VoWiFiService.hangupCall());
        Button bAnswer = UiHelper.createPrimaryButton(this, "接听", R.color.status_ok);
        bAnswer.setOnClickListener(v -> runWithAudioPermission(() -> {
            VoWiFiService.answerCall();
            switchTab(TAB_CALL);
        }));
        card.addView(UiHelper.createButtonRow(this, bDecline, bAnswer));
        incomingBannerContainer.addView(card);
        incomingBannerContainer.setVisibility(View.VISIBLE);
    }

    // ==================== Tab 1: Wi-Fi Calling Voice (iOS Phone Style) ====================

    private void renderCallTab() {
        ImsCallSession.State st = VoWiFiService.callState;
        lastRenderedCallState = st;
        boolean inCall = (st == ImsCallSession.State.DIALING
                || st == ImsCallSession.State.RINGING_OUT
                || st == ImsCallSession.State.INCOMING
                || st == ImsCallSession.State.CONNECTING
                || st == ImsCallSession.State.CONNECTED);

        if (inCall) {
            renderActiveCallCard(st);
            uiHandler.removeCallbacks(callTicker);
            uiHandler.post(callTicker);
            return;
        }

        // Offline reminder card if IMS not registered
        if (!VoWiFiService.isOnline) {
            LinearLayout tipCard = UiHelper.createCard(this);
            TextView tip = new TextView(this);
            tip.setText("当前 IMS 尚未在线，请先在「Wi-Fi 短信」页启动 Wi-Fi Calling 连接。");
            tip.setTextColor(getColor(R.color.text_secondary));
            tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            tipCard.addView(tip);
            Button bGo = UiHelper.createTintedButton(this, "前往连接 Wi-Fi Calling",
                    R.color.accent_blue_soft, R.color.accent_blue);
            bGo.setOnClickListener(v -> switchTab(TAB_SMS));
            tipCard.addView(UiHelper.createButtonRow(this, bGo));
            contentContainer.addView(tipCard);
        }

        // iOS Phone Dialpad Card
        LinearLayout dialCard = UiHelper.createCard(this);
        dialCard.setBackground(UiHelper.roundedRect(getColor(R.color.bg_card), 16, getColor(R.color.divider), this));
        int dPad = UiHelper.dp(this, 16);
        dialCard.setPadding(dPad, dPad, dPad, dPad);

        callDialDisplayView = new TextView(this);
        callDialDisplayView.setGravity(Gravity.CENTER);
        callDialDisplayView.setTextColor(getColor(R.color.text_primary));
        callDialDisplayView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        callDialDisplayView.setTypeface(null, Typeface.BOLD);
        callDialDisplayView.setSingleLine(true);
        callDialDisplayView.setMinimumHeight(UiHelper.dp(this, 44));
        updateDialDisplay();
        dialCard.addView(callDialDisplayView);

        String[][] rows = {
                {"1", "2", "3"},
                {"4", "5", "6"},
                {"7", "8", "9"},
                {"*", "0", "#"}
        };
        String[][] subs = {
                {"", "ABC", "DEF"},
                {"GHI", "JKL", "MNO"},
                {"PQRS", "TUV", "WXYZ"},
                {"", "+", ""}
        };
        int keySize = UiHelper.dp(this, 64);
        for (int r = 0; r < rows.length; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rLp.topMargin = UiHelper.dp(this, 10);
            row.setLayoutParams(rLp);

            for (int c = 0; c < 3; c++) {
                final String digit = rows[r][c];
                final String sub = subs[r][c];
                LinearLayout key = new LinearLayout(this);
                key.setOrientation(LinearLayout.VERTICAL);
                key.setGravity(Gravity.CENTER);
                key.setBackground(UiHelper.roundedRect(getColor(R.color.bg_card_alt), 32, 0, this));
                LinearLayout.LayoutParams kLp = new LinearLayout.LayoutParams(keySize, keySize);
                if (c > 0) kLp.leftMargin = UiHelper.dp(this, 18);
                key.setLayoutParams(kLp);

                TextView tvNum = new TextView(this);
                tvNum.setText(digit);
                tvNum.setTextColor(getColor(R.color.text_primary));
                tvNum.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
                tvNum.setGravity(Gravity.CENTER);
                key.addView(tvNum);

                if (!sub.isEmpty()) {
                    TextView tvSub = new TextView(this);
                    tvSub.setText(sub);
                    tvSub.setTextColor(getColor(R.color.text_secondary));
                    tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
                    tvSub.setGravity(Gravity.CENTER);
                    key.addView(tvSub);
                }

                key.setOnClickListener(v -> {
                    if (dialNumberText.length() < 24) {
                        dialNumberText += digit;
                        updateDialDisplay();
                    }
                });
                if ("0".equals(digit)) {
                    key.setOnLongClickListener(v -> {
                        if (dialNumberText.length() < 24) {
                            dialNumberText += "+";
                            updateDialDisplay();
                        }
                        return true;
                    });
                }
                row.addView(key);
            }
            dialCard.addView(row);
        }

        // Bottom Call Action Row: [ + ]   [ Call Green Circle ]   [ ⌫ ]
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        aLp.topMargin = UiHelper.dp(this, 16);
        actionRow.setLayoutParams(aLp);

        TextView plusBtn = new TextView(this);
        plusBtn.setText("+");
        plusBtn.setGravity(Gravity.CENTER);
        plusBtn.setTextColor(getColor(R.color.accent_blue));
        plusBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        plusBtn.setTypeface(null, Typeface.BOLD);
        plusBtn.setLayoutParams(new LinearLayout.LayoutParams(keySize, keySize));
        plusBtn.setOnClickListener(v -> {
            if (dialNumberText.length() < 24) {
                dialNumberText += "+";
                updateDialDisplay();
            }
        });

        TextView callBtn = new TextView(this);
        callBtn.setText("☎");
        callBtn.setGravity(Gravity.CENTER);
        callBtn.setTextColor(getColor(R.color.white));
        callBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        callBtn.setBackground(UiHelper.roundedRect(getColor(R.color.status_ok), 32, 0, this));
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(keySize, keySize);
        cLp.leftMargin = UiHelper.dp(this, 18);
        cLp.rightMargin = UiHelper.dp(this, 18);
        callBtn.setLayoutParams(cLp);
        callBtn.setOnClickListener(v -> {
            String num = dialNumberText.trim();
            if (num.isEmpty()) {
                Toast.makeText(this, "请先输入要拨打的号码", Toast.LENGTH_SHORT).show();
                return;
            }
            runWithAudioPermission(() -> VoWiFiService.dialAsync(num, err ->
                    runOnUiThread(() -> Toast.makeText(this, err, Toast.LENGTH_LONG).show())));
        });

        TextView delBtn = new TextView(this);
        delBtn.setText("⌫");
        delBtn.setGravity(Gravity.CENTER);
        delBtn.setTextColor(getColor(R.color.text_secondary));
        delBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        delBtn.setLayoutParams(new LinearLayout.LayoutParams(keySize, keySize));
        delBtn.setOnClickListener(v -> {
            if (!dialNumberText.isEmpty()) {
                dialNumberText = dialNumberText.substring(0, dialNumberText.length() - 1);
                updateDialDisplay();
            }
        });
        delBtn.setOnLongClickListener(v -> {
            dialNumberText = "";
            updateDialDisplay();
            return true;
        });

        actionRow.addView(plusBtn);
        actionRow.addView(callBtn);
        actionRow.addView(delBtn);
        dialCard.addView(actionRow);

        // Quick actions row
        Button bClearNum = UiHelper.createButton(this, "清空号码", R.color.bg_card_alt);
        bClearNum.setOnClickListener(v -> {
            dialNumberText = "";
            updateDialDisplay();
        });
        Button bAddPlus = UiHelper.createTintedButton(this, "填入 + 号",
                R.color.accent_blue_soft, R.color.accent_blue);
        bAddPlus.setOnClickListener(v -> {
            if (dialNumberText.length() < 24) {
                dialNumberText += "+";
                updateDialDisplay();
            }
        });
        dialCard.addView(UiHelper.createButtonRow(this, bClearNum, bAddPlus));
        contentContainer.addView(dialCard);

        if (!VoWiFiService.callStatusText.isEmpty()) {
            contentContainer.addView(UiHelper.createSectionHeader(this, "最近通话状态"));
            LinearLayout lastCard = UiHelper.createCard(this);
            lastCard.addView(UiHelper.createKvRow(this,
                    VoWiFiService.callPeer.isEmpty() ? "通话" : VoWiFiService.callPeer,
                    VoWiFiService.callStatusText, 0));
            contentContainer.addView(lastCard);
        }

        // Auto Call Recording toggle + Recordings list (Apple Voice Memos style)
        contentContainer.addView(UiHelper.createSectionHeader(this, "通话录音（默认开启，已同步至 Music/SIMToolCallRecords）"));
        LinearLayout recCard = UiHelper.createCard(this);
        boolean autoRec = CallRecorder.isAutoRecordEnabled(this);
        LinearLayout recToggleRow = new LinearLayout(this);
        recToggleRow.setOrientation(LinearLayout.HORIZONTAL);
        recToggleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView recTitle = new TextView(this);
        recTitle.setText("通话默认自动录音 (WAV)");
        recTitle.setTextColor(getColor(R.color.text_primary));
        recTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        recTitle.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        TextView recBadge = UiHelper.createBadge(this, autoRec ? "已开启" : "已关闭",
                autoRec ? R.color.status_ok : R.color.text_secondary);
        recToggleRow.addView(recTitle);
        recToggleRow.addView(recBadge);
        recToggleRow.setOnClickListener(v -> {
            boolean next = !CallRecorder.isAutoRecordEnabled(this);
            CallRecorder.setAutoRecordEnabled(this, next);
            Toast.makeText(this, next ? "已开启通话默认录音" : "已关闭通话默认录音", Toast.LENGTH_SHORT).show();
            renderCurrentTab();
        });
        recCard.addView(recToggleRow);

        List<File> recordings = CallRecorder.listRecordings(this);
        if (recordings.isEmpty()) {
            recCard.addView(UiHelper.createDivider(this));
            TextView emptyRec = new TextView(this);
            emptyRec.setText("暂无通话录音。接通通话后会自动录制双方声音并显示在这里。");
            emptyRec.setTextColor(getColor(R.color.text_secondary));
            emptyRec.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            emptyRec.setPadding(0, UiHelper.dp(this, 6), 0, UiHelper.dp(this, 2));
            recCard.addView(emptyRec);
        } else {
            for (File f : recordings) {
                recCard.addView(UiHelper.createDivider(this));
                LinearLayout itemRow = new LinearLayout(this);
                itemRow.setOrientation(LinearLayout.HORIZONTAL);
                itemRow.setGravity(Gravity.CENTER_VERTICAL);
                itemRow.setPadding(0, UiHelper.dp(this, 4), 0, UiHelper.dp(this, 4));

                LinearLayout textCol = new LinearLayout(this);
                textCol.setOrientation(LinearLayout.VERTICAL);
                textCol.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));

                TextView tvName = new TextView(this);
                tvName.setText(f.getName());
                tvName.setTextColor(getColor(R.color.text_primary));
                tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                tvName.setTypeface(null, Typeface.BOLD);
                textCol.addView(tvName);

                TextView tvSize = new TextView(this);
                long kb = Math.max(1L, f.length() / 1024L);
                tvSize.setText(kb + " KB · WAV");
                tvSize.setTextColor(getColor(R.color.text_secondary));
                tvSize.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                textCol.addView(tvSize);
                itemRow.addView(textCol);

                boolean isPlaying = f.getAbsolutePath().equals(playingRecordPath);
                TextView playBtn = UiHelper.createBadge(this, isPlaying ? "■ 停止" : "▶ 播放",
                        isPlaying ? R.color.status_err : R.color.accent_blue);
                LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                pLp.rightMargin = UiHelper.dp(this, 6);
                playBtn.setLayoutParams(pLp);
                playBtn.setOnClickListener(v -> togglePlayRecording(f));
                itemRow.addView(playBtn);

                TextView delRecBtn = UiHelper.createBadge(this, "删除", R.color.text_secondary);
                delRecBtn.setOnClickListener(v -> {
                    if (f.getAbsolutePath().equals(playingRecordPath)) {
                        stopRecordPlayer();
                    }
                    CallRecorder.deleteRecording(f);
                    renderCurrentTab();
                });
                itemRow.addView(delRecBtn);
                recCard.addView(itemRow);
            }
        }
        contentContainer.addView(recCard);
    }

    private void togglePlayRecording(File file) {
        if (file.getAbsolutePath().equals(playingRecordPath)) {
            stopRecordPlayer();
            renderCurrentTab();
            return;
        }
        stopRecordPlayer();
        try {
            recordPlayer = new MediaPlayer();
            recordPlayer.setDataSource(file.getAbsolutePath());
            recordPlayer.setOnCompletionListener(mp -> runOnUiThread(() -> {
                stopRecordPlayer();
                if (currentTab == TAB_CALL) renderCurrentTab();
            }));
            recordPlayer.prepare();
            recordPlayer.start();
            playingRecordPath = file.getAbsolutePath();
            renderCurrentTab();
        } catch (Exception e) {
            stopRecordPlayer();
            Toast.makeText(this, "播放失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void stopRecordPlayer() {
        playingRecordPath = "";
        if (recordPlayer != null) {
            try { recordPlayer.stop(); } catch (Exception ignored) {}
            try { recordPlayer.release(); } catch (Exception ignored) {}
            recordPlayer = null;
        }
    }

    private void renderActiveCallCard(ImsCallSession.State st) {
        LinearLayout card = UiHelper.createCard(this);
        card.setBackground(UiHelper.roundedRect(getColor(R.color.bg_card), 18, getColor(R.color.divider), this));
        int pad = UiHelper.dp(this, 20);
        card.setPadding(pad, pad, pad, pad);
        card.setGravity(Gravity.CENTER_HORIZONTAL);

        TextView peer = new TextView(this);
        peer.setText(VoWiFiService.callPeer.isEmpty() ? "Wi-Fi 通话" : VoWiFiService.callPeer);
        peer.setTextColor(getColor(R.color.text_primary));
        peer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        peer.setTypeface(null, Typeface.BOLD);
        peer.setGravity(Gravity.CENTER);
        card.addView(peer);

        callActiveStatusView = new TextView(this);
        callActiveStatusView.setText(VoWiFiService.callStatusText);
        callActiveStatusView.setTextColor(getColor(R.color.status_ok));
        callActiveStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        callActiveStatusView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sLp.topMargin = UiHelper.dp(this, 6);
        callActiveStatusView.setLayoutParams(sLp);
        card.addView(callActiveStatusView);

        callActiveTimerView = new TextView(this);
        callActiveTimerView.setText("00:00");
        callActiveTimerView.setTextColor(getColor(R.color.text_secondary));
        callActiveTimerView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        callActiveTimerView.setTypeface(Typeface.MONOSPACE);
        callActiveTimerView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tLp.topMargin = UiHelper.dp(this, 4);
        callActiveTimerView.setLayoutParams(tLp);
        card.addView(callActiveTimerView);

        LinearLayout badgeRow = new LinearLayout(this);
        badgeRow.setOrientation(LinearLayout.HORIZONTAL);
        badgeRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        brLp.topMargin = UiHelper.dp(this, 10);
        brLp.bottomMargin = UiHelper.dp(this, 20);
        badgeRow.setLayoutParams(brLp);

        callActiveMetaView = UiHelper.createBadge(this, "等待媒体协商...", R.color.accent_blue);
        badgeRow.addView(callActiveMetaView);

        callActiveRecBadge = UiHelper.createBadge(this, "● 录音中", R.color.status_err);
        LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rbLp.leftMargin = UiHelper.dp(this, 8);
        callActiveRecBadge.setLayoutParams(rbLp);
        callActiveRecBadge.setVisibility(VoWiFiService.callRecording ? View.VISIBLE : View.GONE);
        badgeRow.addView(callActiveRecBadge);
        card.addView(badgeRow);

        if (st == ImsCallSession.State.INCOMING) {
            Button bDecline = UiHelper.createTintedButton(this, "拒接", R.color.status_err_soft, R.color.status_err);
            bDecline.setOnClickListener(v -> VoWiFiService.hangupCall());
            Button bAnswer = UiHelper.createPrimaryButton(this, "接听来电", R.color.status_ok);
            bAnswer.setOnClickListener(v -> runWithAudioPermission(VoWiFiService::answerCall));
            card.addView(UiHelper.createButtonRow(this, bDecline, bAnswer));
        } else {
            callMuteBtn = UiHelper.createButton(this, "静音", R.color.bg_card_alt);
            callMuteBtn.setOnClickListener(v -> VoWiFiService.toggleMute());
            callSpeakerBtn = UiHelper.createButton(this, "免提", R.color.bg_card_alt);
            callSpeakerBtn.setOnClickListener(v -> VoWiFiService.toggleSpeaker());
            Button dtmfToggleBtn = UiHelper.createTintedButton(this,
                    callDtmfExpanded ? "收起键盘" : "按键键盘",
                    R.color.accent_blue_soft, R.color.accent_blue);
            dtmfToggleBtn.setOnClickListener(v -> {
                callDtmfExpanded = !callDtmfExpanded;
                renderCurrentTab();
            });
            card.addView(UiHelper.createButtonRow(this, callMuteBtn, callSpeakerBtn, dtmfToggleBtn));

            if (callDtmfExpanded) {
                LinearLayout dtmfBox = new LinearLayout(this);
                dtmfBox.setOrientation(LinearLayout.VERTICAL);
                dtmfBox.setBackground(UiHelper.roundedRect(getColor(R.color.bg_card_alt), 12, 0, this));
                int dp8 = UiHelper.dp(this, 8);
                dtmfBox.setPadding(dp8, dp8, dp8, dp8);
                LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                dLp.topMargin = UiHelper.dp(this, 10);
                dtmfBox.setLayoutParams(dLp);

                TextView dtmfReadout = new TextView(this);
                dtmfReadout.setText(callDtmfSent.isEmpty() ? "点击发送 DTMF 按键音（用于语音菜单）" : ("已发送: " + callDtmfSent));
                dtmfReadout.setTextColor(getColor(R.color.text_secondary));
                dtmfReadout.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                dtmfReadout.setGravity(Gravity.CENTER);
                dtmfBox.addView(dtmfReadout);

                String[][] dRows = {{"1", "2", "3"}, {"4", "5", "6"}, {"7", "8", "9"}, {"*", "0", "#"}};
                for (String[] dr : dRows) {
                    Button b0 = UiHelper.createButton(this, dr[0], R.color.bg_card);
                    Button b1 = UiHelper.createButton(this, dr[1], R.color.bg_card);
                    Button b2 = UiHelper.createButton(this, dr[2], R.color.bg_card);
                    Button[] arr = {b0, b1, b2};
                    for (int i = 0; i < 3; i++) {
                        final char ch = dr[i].charAt(0);
                        arr[i].setOnClickListener(v -> {
                            VoWiFiService.sendDtmf(ch);
                            callDtmfSent += ch;
                            dtmfReadout.setText("已发送: " + callDtmfSent);
                        });
                    }
                    dtmfBox.addView(UiHelper.createButtonRow(this, b0, b1, b2));
                }
                card.addView(dtmfBox);
            }

            Button bHangup = UiHelper.createPrimaryButton(this, "挂断通话", R.color.status_err);
            LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            hLp.topMargin = UiHelper.dp(this, 14);
            bHangup.setLayoutParams(hLp);
            bHangup.setOnClickListener(v -> {
                callDtmfExpanded = false;
                callDtmfSent = "";
                VoWiFiService.hangupCall();
            });
            card.addView(bHangup);
        }
        contentContainer.addView(card);
        updateCallLiveViews();
    }

    private void updateDialDisplay() {
        if (callDialDisplayView == null) return;
        if (dialNumberText.isEmpty()) {
            callDialDisplayView.setText("输入号码");
            callDialDisplayView.setTextColor(getColor(R.color.text_secondary));
        } else {
            callDialDisplayView.setText(dialNumberText);
            callDialDisplayView.setTextColor(getColor(R.color.text_primary));
        }
    }

    private void updateCallLiveViews() {
        if (currentTab != TAB_CALL) return;
        ImsCallSession.State st = VoWiFiService.callState;
        boolean wasInCall = (lastRenderedCallState != ImsCallSession.State.IDLE
                && lastRenderedCallState != ImsCallSession.State.ENDED);
        boolean nowInCall = (st != ImsCallSession.State.IDLE && st != ImsCallSession.State.ENDED);
        if (wasInCall != nowInCall || (lastRenderedCallState == ImsCallSession.State.INCOMING && st != ImsCallSession.State.INCOMING)) {
            renderCurrentTab();
            return;
        }
        if (callActiveStatusView != null) {
            callActiveStatusView.setText(VoWiFiService.callStatusText);
        }
        if (callActiveTimerView != null) {
            if (VoWiFiService.callConnectedAtMs > 0) {
                long sec = Math.max(0, (System.currentTimeMillis() - VoWiFiService.callConnectedAtMs) / 1000L);
                callActiveTimerView.setText(String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60));
            } else {
                callActiveTimerView.setText("00:00");
            }
        }
        if (callActiveMetaView != null) {
            String meta = VoWiFiService.callCodec.isEmpty() ? "媒体协商中..."
                    : (VoWiFiService.callCodec + " · " + VoWiFiService.callRtpStats);
            callActiveMetaView.setText(meta);
        }
        if (callActiveRecBadge != null) {
            callActiveRecBadge.setVisibility(VoWiFiService.callRecording ? View.VISIBLE : View.GONE);
        }
        if (callMuteBtn != null) {
            callMuteBtn.setText(VoWiFiService.callMuted ? "已静音" : "静音");
            callMuteBtn.setBackground(UiHelper.roundedRect(
                    getColor(VoWiFiService.callMuted ? R.color.accent_blue : R.color.bg_segment), 10, 0, this));
            callMuteBtn.setTextColor(getColor(VoWiFiService.callMuted ? R.color.white : R.color.text_primary));
        }
        if (callSpeakerBtn != null) {
            callSpeakerBtn.setText(VoWiFiService.callSpeaker ? "免提已开" : "免提");
            callSpeakerBtn.setBackground(UiHelper.roundedRect(
                    getColor(VoWiFiService.callSpeaker ? R.color.accent_blue : R.color.bg_segment), 10, 0, this));
            callSpeakerBtn.setTextColor(getColor(VoWiFiService.callSpeaker ? R.color.white : R.color.text_primary));
        }
    }

    // ==================== Tab 0: Wi-Fi Calling SMS (SIMHub + iMessage Style) ====================

    private void renderSmsTab() {
        SimInfoRepository.SimSlotInfo sim = getSelectedSim();

        // SIMHub-style Hero Card
        LinearLayout heroCard = UiHelper.createCard(this);
        heroCard.setBackground(UiHelper.roundedRect(getColor(R.color.bg_card), 16, getColor(R.color.divider), this));
        int heroPad = UiHelper.dp(this, 16);
        heroCard.setPadding(heroPad, heroPad, heroPad, heroPad);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView simCaption = new TextView(this);
        simCaption.setText(sim != null ? sim.displayLabel() : "本机 SIM 卡槽");
        simCaption.setTextColor(getColor(R.color.text_secondary));
        simCaption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        simCaption.setTypeface(null, Typeface.BOLD);
        simCaption.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        smsStatusBadge = UiHelper.createBadge(this, "未连接", R.color.text_secondary);
        topRow.addView(simCaption);
        topRow.addView(smsStatusBadge);
        heroCard.addView(topRow);

        smsHeroNumberView = new TextView(this);
        smsHeroNumberView.setText("Wi-Fi Calling 短信");
        smsHeroNumberView.setTextColor(getColor(R.color.text_primary));
        smsHeroNumberView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        smsHeroNumberView.setTypeface(null, Typeface.BOLD);
        smsHeroNumberView.setTextIsSelectable(true);
        LinearLayout.LayoutParams numLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        numLp.topMargin = UiHelper.dp(this, 8);
        smsHeroNumberView.setLayoutParams(numLp);
        heroCard.addView(smsHeroNumberView);

        smsInfoView = new TextView(this);
        smsInfoView.setTextColor(getColor(R.color.text_secondary));
        smsInfoView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        infoLp.topMargin = UiHelper.dp(this, 4);
        infoLp.bottomMargin = UiHelper.dp(this, 8);
        smsInfoView.setLayoutParams(infoLp);
        heroCard.addView(smsInfoView);

        addSimSelector(heroCard);

        smsPrimaryActionBtn = UiHelper.createPrimaryButton(this, "启动 Wi-Fi Calling 在线", R.color.status_ok);
        LinearLayout.LayoutParams ctaLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ctaLp.topMargin = UiHelper.dp(this, 6);
        smsPrimaryActionBtn.setLayoutParams(ctaLp);
        smsPrimaryActionBtn.setOnClickListener(v -> {
            if (VoWiFiService.isOnline || VoWiFiService.isConnecting) {
                Intent intent = new Intent(this, VoWiFiService.class);
                intent.setAction(VoWiFiService.ACTION_STOP);
                startService(intent);
            } else {
                if (sim == null || sim.simRowId < 0) {
                    Toast.makeText(this, "请先选择有效已插卡的卡槽", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (smsSmscField != null) {
                    smscInputText = smsSmscField.getText().toString().trim();
                }
                smsLogExpanded = true;
                Intent intent = new Intent(this, VoWiFiService.class);
                intent.setAction(VoWiFiService.ACTION_START);
                intent.putExtra(VoWiFiService.EXTRA_SUB_ID, sim.simRowId);
                intent.putExtra(VoWiFiService.EXTRA_MCC, sim.getMcc());
                intent.putExtra(VoWiFiService.EXTRA_MNC, sim.getMnc());
                intent.putExtra(VoWiFiService.EXTRA_EPDG, customEpdgText);
                startForegroundService(intent);
            }
        });
        heroCard.addView(smsPrimaryActionBtn);

        Button bToggleLog = UiHelper.createTintedButton(this,
                smsLogExpanded ? "收起连接日志" : "展开连接日志",
                R.color.accent_blue_soft, R.color.accent_blue);
        bToggleLog.setOnClickListener(v -> {
            smsLogExpanded = !smsLogExpanded;
            bToggleLog.setText(smsLogExpanded ? "收起连接日志" : "展开连接日志");
            if (smsLogBox != null) {
                smsLogBox.setVisibility(smsLogExpanded ? View.VISIBLE : View.GONE);
            }
        });

        Button bCopyLog = UiHelper.createTintedButton(this, "复制日志",
                R.color.bg_segment, R.color.text_primary);
        bCopyLog.setOnClickListener(v -> copyText(VoWiFiService.getLogText(), "已复制连接日志"));
        heroCard.addView(UiHelper.createButtonRow(this, bToggleLog, bCopyLog));

        smsLogBox = new LinearLayout(this);
        smsLogBox.setOrientation(LinearLayout.VERTICAL);
        smsLogBox.setBackground(UiHelper.roundedRect(getColor(R.color.bg_card_alt), 10, 0, this));
        int logPad = UiHelper.dp(this, 10);
        smsLogBox.setPadding(logPad, logPad, logPad, logPad);
        LinearLayout.LayoutParams lbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lbLp.topMargin = UiHelper.dp(this, 10);
        smsLogBox.setLayoutParams(lbLp);
        smsLogBox.setVisibility(smsLogExpanded ? View.VISIBLE : View.GONE);

        smsLogView = new TextView(this);
        smsLogView.setTextColor(getColor(R.color.text_mono));
        smsLogView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        smsLogView.setTypeface(Typeface.MONOSPACE);
        smsLogView.setTextIsSelectable(true);
        smsLogBox.addView(smsLogView);
        heroCard.addView(smsLogBox);
        contentContainer.addView(heroCard);

        // Compose SMS Section
        contentContainer.addView(UiHelper.createSectionHeader(this, "发送 Wi-Fi 短信"));
        LinearLayout sendCard = UiHelper.createCard(this);

        EditText etTo = UiHelper.createInput(this, "收件人（如 85075 或 +44...）",
                smsRecipientText, InputType.TYPE_CLASS_PHONE);
        ((LinearLayout.LayoutParams) etTo.getLayoutParams()).topMargin = 0;
        sendCard.addView(etTo);

        EditText etBody = UiHelper.createInput(this, "输入短信内容",
                smsBodyText, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etBody.setMinLines(2);
        sendCard.addView(etBody);

        smsSmscField = UiHelper.createInput(this, "SMSC 短信中心（自动读取本机 SIM，可留空）",
                VoWiFiService.learnedSmsc.isEmpty() ? smscInputText : VoWiFiService.learnedSmsc,
                InputType.TYPE_CLASS_PHONE);
        smsSmscField.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sendCard.addView(smsSmscField);

        Button bSend = UiHelper.createPrimaryButton(this, "发送短信", R.color.accent_blue);
        bSend.setOnClickListener(v -> {
            smsRecipientText = etTo.getText().toString().trim();
            smsBodyText = etBody.getText().toString();
            smscInputText = smsSmscField.getText().toString().trim();
            if (smsRecipientText.isEmpty() || smsBodyText.isEmpty()) {
                Toast.makeText(this, "请输入收件人和短信内容", Toast.LENGTH_SHORT).show();
                return;
            }
            VoWiFiService.sendSmsAsync(getApplicationContext(), smsRecipientText, smscInputText, smsBodyText, msg ->
                    runOnUiThread(() -> {
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                        if (msg.startsWith("已发送")) {
                            smsBodyText = "";
                            etBody.setText("");
                        }
                        updateSmsLiveViews();
                    }));
        });
        sendCard.addView(UiHelper.createButtonRow(this, bSend));
        contentContainer.addView(sendCard);

        // iMessage-Style History Section
        LinearLayout histHeaderRow = new LinearLayout(this);
        histHeaderRow.setOrientation(LinearLayout.HORIZONTAL);
        histHeaderRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hhLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hhLp.topMargin = UiHelper.dp(this, 12);
        hhLp.bottomMargin = UiHelper.dp(this, 6);
        histHeaderRow.setLayoutParams(hhLp);

        TextView histTitle = new TextView(this);
        histTitle.setText("短信记录（点气泡可复制）");
        histTitle.setTextColor(getColor(R.color.text_section));
        histTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        histTitle.setPadding(UiHelper.dp(this, 14), 0, 0, 0);
        histTitle.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));

        TextView clearLink = new TextView(this);
        clearLink.setText("清空记录");
        clearLink.setTextColor(getColor(R.color.status_err));
        clearLink.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        clearLink.setPadding(UiHelper.dp(this, 10), UiHelper.dp(this, 2), UiHelper.dp(this, 10), UiHelper.dp(this, 2));
        clearLink.setOnClickListener(v -> {
            SmsStore.clear(this);
            updateSmsLiveViews();
        });
        histHeaderRow.addView(histTitle);
        histHeaderRow.addView(clearLink);
        contentContainer.addView(histHeaderRow);

        LinearLayout histCard = UiHelper.createCard(this);
        smsListContainer = new LinearLayout(this);
        smsListContainer.setOrientation(LinearLayout.VERTICAL);
        histCard.addView(smsListContainer);
        contentContainer.addView(histCard);

        updateSmsLiveViews();
    }

    private void updateSmsLiveViews() {
        if (currentTab != TAB_SMS || smsStatusBadge == null) return;

        String badgeTxt = VoWiFiService.isOnline ? "● IMS 在线"
                : (VoWiFiService.isConnecting ? "● 连接中" : "● 未连接");
        int badgeColor = VoWiFiService.isOnline ? R.color.status_ok
                : (VoWiFiService.isConnecting ? R.color.status_warn : R.color.text_secondary);
        smsStatusBadge.setText(badgeTxt);
        int color = getColor(badgeColor);
        smsStatusBadge.setTextColor(color);
        smsStatusBadge.setBackground(UiHelper.roundedRect((color & 0x00FFFFFF) | 0x22000000, 99, 0, this));

        if (smsHeroNumberView != null) {
            smsHeroNumberView.setText(VoWiFiService.ownNumber.isEmpty()
                    ? "Wi-Fi Calling 短信"
                    : VoWiFiService.ownNumber);
        }
        if (smsInfoView != null) {
            StringBuilder info = new StringBuilder(VoWiFiService.stateLabel);
            if (!VoWiFiService.tunnelIp.isEmpty()) {
                info.append("\n隧道 ").append(VoWiFiService.tunnelIp)
                        .append(" · P-CSCF ").append(VoWiFiService.pcscfIp);
            }
            if (!VoWiFiService.learnedSmsc.isEmpty()) {
                info.append(" · SMSC ").append(VoWiFiService.learnedSmsc);
            }
            smsInfoView.setText(info.toString());
        }
        if (smsPrimaryActionBtn != null) {
            if (VoWiFiService.isOnline || VoWiFiService.isConnecting) {
                smsPrimaryActionBtn.setText("断开 Wi-Fi Calling");
                smsPrimaryActionBtn.setTextColor(getColor(R.color.status_err));
                smsPrimaryActionBtn.setBackground(UiHelper.roundedRect(getColor(R.color.status_err_soft), 12, 0, this));
            } else {
                smsPrimaryActionBtn.setText("启动 Wi-Fi Calling 在线");
                smsPrimaryActionBtn.setTextColor(getColor(R.color.white));
                smsPrimaryActionBtn.setBackground(UiHelper.roundedRect(getColor(R.color.status_ok), 12, 0, this));
            }
        }
        if (smsLogView != null) {
            smsLogView.setText(VoWiFiService.getLogText());
        }
        if (smsListContainer != null) {
            smsListContainer.removeAllViews();
            List<SmsStore.SmsItem> items = SmsStore.loadAll(this);
            if (items.isEmpty()) {
                TextView empty = new TextView(this);
                empty.setText("暂无短信记录。连接上线后，发往本机号码的 Wi-Fi 短信会像 iMessage 一样显示在这里。");
                empty.setTextColor(getColor(R.color.text_secondary));
                empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                empty.setGravity(Gravity.CENTER);
                empty.setPadding(UiHelper.dp(this, 8), UiHelper.dp(this, 16), UiHelper.dp(this, 8), UiHelper.dp(this, 16));
                smsListContainer.addView(empty);
            } else {
                for (SmsStore.SmsItem item : items) {
                    LinearLayout wrapper = new LinearLayout(this);
                    wrapper.setOrientation(LinearLayout.VERTICAL);
                    wrapper.setGravity(item.incoming ? Gravity.START : Gravity.END);
                    LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    wLp.topMargin = UiHelper.dp(this, 8);
                    wrapper.setLayoutParams(wLp);

                    TextView meta = new TextView(this);
                    meta.setText((item.incoming ? item.peer : ("发给 " + item.peer)) + "  " + item.time);
                    meta.setTextColor(getColor(R.color.text_secondary));
                    meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                    meta.setPadding(UiHelper.dp(this, 4), 0, UiHelper.dp(this, 4), UiHelper.dp(this, 3));
                    wrapper.addView(meta);

                    TextView bubble = new TextView(this);
                    bubble.setText(item.text);
                    bubble.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                    bubble.setTextColor(getColor(item.incoming ? R.color.text_primary : R.color.white));
                    bubble.setBackground(UiHelper.roundedRect(
                            getColor(item.incoming ? R.color.bubble_in : R.color.bubble_out), 18, 0, this));
                    bubble.setPadding(UiHelper.dp(this, 14), UiHelper.dp(this, 10), UiHelper.dp(this, 14), UiHelper.dp(this, 10));
                    LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    if (item.incoming) {
                        bLp.rightMargin = UiHelper.dp(this, 36);
                    } else {
                        bLp.leftMargin = UiHelper.dp(this, 36);
                    }
                    bubble.setLayoutParams(bLp);
                    bubble.setOnClickListener(v -> copyText(item.text, "已复制短信内容"));
                    wrapper.addView(bubble);

                    smsListContainer.addView(wrapper);
                }
            }
        }
    }

    // ==================== Tab 1: SIM & Environment Status ====================

    private void renderStatusTab() {
        contentContainer.addView(UiHelper.createSectionHeader(this, "设备与网络环境"));
        LinearLayout envCard = UiHelper.createCard(this);

        addKvWithDivider(envCard, "设备 / 系统", snapshot.deviceModel, 0, false);
        addKvWithDivider(envCard, "SELinux / 区域",
                snapshot.selinuxMode + " / " + SimInfoRepository.nonEmpty(snapshot.oemRegion, "未知"), 0, true);
        addKvWithDivider(envCard, "移动数据开关",
                SimInfoRepository.flagText(snapshot.mobileDataEnabled),
                snapshot.mobileDataEnabled == 1 ? R.color.status_ok : R.color.status_warn, true);
        addKvWithDivider(envCard, "全局数据漫游",
                SimInfoRepository.flagText(snapshot.globalDataRoaming), 0, true);
        addKvWithDivider(envCard, "飞行模式",
                snapshot.airplaneModeOn == 1 ? "已开启" : "已关闭",
                snapshot.airplaneModeOn == 1 ? R.color.status_warn : R.color.status_ok, true);
        addKvWithDivider(envCard, "WLAN (wlan0)", snapshot.wifiSummary, 0, true);
        addKvWithDivider(envCard, "ePDG IPsec (xfrm)",
                snapshot.ipsecSaCount > 0 ? ("已建立 (" + snapshot.ipsecSaCount + " 条 SA)") : "未建立 (0)",
                snapshot.ipsecSaCount > 0 ? R.color.status_ok : R.color.text_secondary, true);
        String dbgSummary = String.format("VoLTE=%s · VT=%s · WFC=%s",
                SimInfoRepository.nonEmpty(snapshot.dbgVolteOvr, "-"),
                SimInfoRepository.nonEmpty(snapshot.dbgVtOvr, "-"),
                SimInfoRepository.nonEmpty(snapshot.dbgWfcOvr, "-"));
        addKvWithDivider(envCard, "IMS 覆盖属性", dbgSummary, 0, true);
        addKvWithDivider(envCard, "IMS 守护进程",
                snapshot.imsProcesses.isEmpty() ? "未检测到（需 Root）" : String.join(", ", snapshot.imsProcesses),
                snapshot.imsProcesses.isEmpty() ? R.color.text_secondary : R.color.status_ok, true);
        if (!snapshot.errorNote.isEmpty()) {
            addKvWithDivider(envCard, "提示", snapshot.errorNote, R.color.status_err, true);
        }
        contentContainer.addView(envCard);

        for (SimInfoRepository.SimSlotInfo sim : snapshot.sims) {
            contentContainer.addView(UiHelper.createSectionHeader(this, sim.displayLabel()));
            contentContainer.addView(buildSimCard(sim));
        }
    }

    private void addKvWithDivider(LinearLayout parent, String key, String value, int colorRes, boolean withDivider) {
        if (withDivider) {
            parent.addView(UiHelper.createDivider(this));
        }
        parent.addView(UiHelper.createKvRow(this, key, value, colorRes));
    }

    private LinearLayout buildSimCard(SimInfoRepository.SimSlotInfo sim) {
        LinearLayout card = UiHelper.createCard(this);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hLp.bottomMargin = UiHelper.dp(this, 8);
        header.setLayoutParams(hLp);

        boolean loaded = "LOADED".equalsIgnoreCase(sim.simState) || "READY".equalsIgnoreCase(sim.simState);
        if (loaded && sim.slotIndex >= 0) {
            String wfcBadgeText = sim.liveVowifiRegistered ? "原生 Wi-Fi Calling"
                    : (sim.liveVolteRegistered ? "VoLTE 在线" : "未走原生 WFC");
            int wfcBadgeColor = sim.liveVowifiRegistered ? R.color.status_ok
                    : (sim.liveVolteRegistered ? R.color.accent_blue : R.color.status_warn);
            TextView wfcBadge = UiHelper.createBadge(this, wfcBadgeText, wfcBadgeColor);
            LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            wLp.rightMargin = UiHelper.dp(this, 6);
            wfcBadge.setLayoutParams(wLp);
            header.addView(wfcBadge);
        }
        header.addView(UiHelper.createBadge(this,
                SimInfoRepository.nonEmpty(sim.simState, "UNKNOWN"),
                loaded ? R.color.status_ok : R.color.text_secondary));
        card.addView(header);

        addKvWithDivider(card, "归属 MCC/MNC",
                SimInfoRepository.nonEmpty(sim.simOperatorNumeric, "-")
                        + (sim.simCountry.isEmpty() ? "" : " (" + sim.simCountry + ")"), 0, false);
        if (!sim.iccId.isEmpty()) {
            addKvWithDivider(card, "ICCID", sim.iccId, 0, true);
        }

        if (sim.slotIndex >= 0) {
            card.addView(UiHelper.createSectionSubtitle(this, "驻网与信号"));
            String regNet = SimInfoRepository.nonEmpty(sim.networkOperatorName, "无服务");
            if (!sim.networkOperatorNumeric.isEmpty()) {
                regNet += " (" + sim.networkOperatorNumeric + ")";
            }
            if (sim.isRoaming) regNet += " [漫游]";
            addKvWithDivider(card, "当前驻网", regNet, 0, false);
            addKvWithDivider(card, "网络制式", SimInfoRepository.nonEmpty(sim.networkType, "Unknown"), 0, true);
            if (!sim.voiceRegState.isEmpty() || !sim.dataRegState.isEmpty()) {
                addKvWithDivider(card, "CS / PS 状态",
                        SimInfoRepository.nonEmpty(sim.voiceRegState, "-") + " / "
                                + SimInfoRepository.nonEmpty(sim.dataRegState, "-"), 0, true);
            }
            if (!sim.signalSummary.isEmpty()) {
                addKvWithDivider(card, "信号指标", sim.signalSummary, R.color.accent_blue, true);
            }
            if (!sim.cellSummary.isEmpty()) {
                addKvWithDivider(card, "基站小区", sim.cellSummary, 0, true);
            }

            card.addView(UiHelper.createSectionSubtitle(this, "IMS / VoLTE / VoWiFi 配置"));
            addKvWithDivider(card, "原生 Wi-Fi Calling",
                    sim.liveVowifiRegistered ? "已注册 (IWLAN)" : "未注册",
                    sim.liveVowifiRegistered ? R.color.status_ok : R.color.status_warn, false);
            String techDetail = sim.imsRegTech + (sim.liveImsDetail.isEmpty() ? "" : " (" + sim.liveImsDetail + ")");
            addKvWithDivider(card, "IMS 实时制式", techDetail,
                    sim.liveVowifiRegistered ? R.color.status_ok
                            : (sim.liveVolteRegistered ? R.color.accent_blue : 0), true);
            addKvWithDivider(card, "VoLTE / VoWiFi (siminfo)",
                    SimInfoRepository.flagText(sim.volteVtEnabled) + " / "
                            + SimInfoRepository.flagText(sim.wfcImsEnabled), 0, true);
            addKvWithDivider(card, "WFC 偏好 / 漫游开关",
                    SimInfoRepository.wfcModeText(sim.wfcImsMode) + " / "
                            + SimInfoRepository.flagText(sim.wfcRoamingEnabled), 0, true);
            if (!sim.carrierVolteAvail.isEmpty() || !sim.carrierWfcAvail.isEmpty()) {
                addKvWithDivider(card, "CarrierConfig",
                        "VoLTE=" + SimInfoRepository.nonEmpty(sim.carrierVolteAvail, "-")
                                + "  WFC=" + SimInfoRepository.nonEmpty(sim.carrierWfcAvail, "-"), 0, true);
            }
            addKvWithDivider(card, "首选制式 / 数据漫游",
                    (sim.preferredNetworkMode >= 0 ? String.valueOf(sim.preferredNetworkMode) : "默认")
                            + " / " + SimInfoRepository.flagText(sim.dataRoaming), 0, true);

            if (!sim.preferApn.isEmpty()) {
                card.addView(UiHelper.createSectionSubtitle(this, "当前首选 APN"));
                addKvWithDivider(card, "名称 / APN",
                        sim.preferApn.name + " / " + sim.preferApn.apn, R.color.accent_blue, false);
                addKvWithDivider(card, "类型 / 协议",
                        SimInfoRepository.nonEmpty(sim.preferApn.type, "-") + " / "
                                + SimInfoRepository.nonEmpty(sim.preferApn.protocol, "-"), 0, true);
                if (!sim.preferApn.proxy.isEmpty()) {
                    addKvWithDivider(card, "代理", sim.preferApn.proxy + ":" + sim.preferApn.port, 0, true);
                }
            }
        }
        return card;
    }

    // ==================== Tab 2: Quick Settings (iOS Settings Style) ====================

    private void renderSettingsTab() {
        contentContainer.addView(UiHelper.createSectionHeader(this, "系统与 eSIM 快捷入口"));
        LinearLayout jumpList = UiHelper.createGroupedListCard(this);
        jumpList.addView(UiHelper.createSettingsRow(this, "46", R.color.accent_blue,
                "手机信息", "*#*#4636#*#*", v -> launchSystemTarget(
                        new Intent().setComponent(new ComponentName("com.android.phone", "com.android.phone.settings.RadioInfo")),
                        "com.android.phone/.settings.RadioInfo", null)));
        jumpList.addView(UiHelper.createInsetDivider(this));
        jumpList.addView(UiHelper.createSettingsRow(this, "Wi", R.color.status_ok,
                "WLAN 通话设置", "原生 WFC", v -> launchSystemTarget(
                        new Intent("android.settings.WIFI_CALLING_SETTINGS"),
                        null, "android.settings.WIFI_CALLING_SETTINGS")));
        jumpList.addView(UiHelper.createInsetDivider(this));
        jumpList.addView(UiHelper.createSettingsRow(this, "AP", R.color.status_warn,
                "APN 接入点设置", "", v -> launchSystemTarget(
                        new Intent(Settings.ACTION_APN_SETTINGS), null, Settings.ACTION_APN_SETTINGS)));
        jumpList.addView(UiHelper.createInsetDivider(this));
        jumpList.addView(UiHelper.createSettingsRow(this, "网", R.color.accent_teal,
                "移动网络与选网", "", v -> launchSystemTarget(
                        new Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS),
                        null, Settings.ACTION_NETWORK_OPERATOR_SETTINGS)));
        jumpList.addView(UiHelper.createInsetDivider(this));
        jumpList.addView(UiHelper.createSettingsRow(this, "eS", R.color.accent_blue,
                "打开 OpenEUICC", "eSIM 管理", v -> launchApp("im.angry.openeuicc", "OpenEUICC")));
        jumpList.addView(UiHelper.createInsetDivider(this));
        jumpList.addView(UiHelper.createSettingsRow(this, "Ea", R.color.text_secondary,
                "打开 EasyEUICC", "", v -> launchApp("im.angry.easyeuicc", "EasyEUICC")));
        contentContainer.addView(jumpList);

        // Network Controls
        contentContainer.addView(UiHelper.createSectionHeader(this, "常用网络开关与选网（Root）"));
        LinearLayout netCard = UiHelper.createCard(this);
        SimInfoRepository.SimSlotInfo targetSim = getSelectedSim();
        addSimSelector(netCard);

        Button bDataOn = UiHelper.createTintedButton(this, "开启移动数据", R.color.status_ok_soft, R.color.status_ok);
        bDataOn.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.setMobileDataEnabled(true)));
        Button bDataOff = UiHelper.createButton(this, "关闭移动数据", R.color.bg_card_alt);
        bDataOff.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.setMobileDataEnabled(false)));
        netCard.addView(UiHelper.createButtonRow(this, bDataOn, bDataOff));

        int subId = targetSim != null ? targetSim.simRowId : -1;
        Button bRoamOn = UiHelper.createTintedButton(this, "开启数据漫游", R.color.accent_blue_soft, R.color.accent_blue);
        bRoamOn.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.setDataRoaming(subId, true)));
        Button bRoamOff = UiHelper.createButton(this, "关闭数据漫游", R.color.bg_card_alt);
        bRoamOff.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.setDataRoaming(subId, false)));
        netCard.addView(UiHelper.createButtonRow(this, bRoamOn, bRoamOff));

        Button bAirOn = UiHelper.createButton(this, "开飞行模式", R.color.bg_card_alt);
        bAirOn.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.setAirplaneMode(true)));
        Button bAirOff = UiHelper.createButton(this, "关飞行模式", R.color.bg_card_alt);
        bAirOff.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.setAirplaneMode(false)));
        Button bAirCycle = UiHelper.createTintedButton(this, "一键重搜网", R.color.accent_blue_soft, R.color.accent_blue);
        bAirCycle.setOnClickListener(v -> runBgOp(SimInfoRepository::cycleAirplaneMode));
        netCard.addView(UiHelper.createButtonRow(this, bAirOn, bAirOff, bAirCycle));

        netCard.addView(UiHelper.createSectionSubtitle(this, "首选网络制式"));
        Button bLteOnly = UiHelper.createButton(this, "仅 LTE (11)", R.color.bg_card_alt);
        bLteOnly.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.setPreferredNetworkMode(subId, 11)));
        Button bLteWcdmaGsm = UiHelper.createButton(this, "4G/3G/2G (9)", R.color.bg_card_alt);
        bLteWcdmaGsm.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.setPreferredNetworkMode(subId, 9)));
        Button bNrAll = UiHelper.createButton(this, "5G/4G/3G (26)", R.color.bg_card_alt);
        bNrAll.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.setPreferredNetworkMode(subId, 26)));
        netCard.addView(UiHelper.createButtonRow(this, bLteOnly, bLteWcdmaGsm, bNrAll));
        contentContainer.addView(netCard);

        // VoLTE / VoWiFi / APN Controls
        contentContainer.addView(UiHelper.createSectionHeader(this, "VoLTE / VoWiFi 与 APN 写入（Root）"));
        LinearLayout imsCard = UiHelper.createCard(this);

        Button bDbgOn = UiHelper.createPrimaryButton(this, "开启底层 VoLTE / VoWiFi 覆盖属性", R.color.accent_blue);
        bDbgOn.setOnClickListener(v -> runBgOp(SimInfoRepository::enableImsDebugOverrides));
        imsCard.addView(UiHelper.createButtonRow(this, bDbgOn));

        Button bVolteOn = UiHelper.createButton(this, "VoLTE = 1", R.color.bg_card_alt);
        bVolteOn.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.updateSimInfoField(subId, "volte_vt_enabled", 1)));
        Button bWfcOn = UiHelper.createButton(this, "WFC = 1", R.color.bg_card_alt);
        bWfcOn.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.updateSimInfoField(subId, "wfc_ims_enabled", 1)));
        imsCard.addView(UiHelper.createButtonRow(this, bVolteOn, bWfcOn));

        Button bWfcOff = UiHelper.createButton(this, "WFC = 0", R.color.bg_card_alt);
        bWfcOff.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.updateSimInfoField(subId, "wfc_ims_enabled", 0)));
        Button bWfcRoamOn = UiHelper.createButton(this, "漫游 WFC = 1", R.color.bg_card_alt);
        bWfcRoamOn.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.updateSimInfoField(subId, "wfc_ims_roaming_enabled", 1)));
        imsCard.addView(UiHelper.createButtonRow(this, bWfcOff, bWfcRoamOn));

        Button bModeWifiOnly = UiHelper.createButton(this, "仅 Wi-Fi (0)", R.color.bg_card_alt);
        bModeWifiOnly.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.updateSimInfoField(subId, "wfc_ims_mode", 0)));
        Button bModeWifiPref = UiHelper.createButton(this, "Wi-Fi 优先 (2)", R.color.bg_card_alt);
        bModeWifiPref.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.updateSimInfoField(subId, "wfc_ims_mode", 2)));
        Button bModeCellPref = UiHelper.createButton(this, "蜂窝优先 (1)", R.color.bg_card_alt);
        bModeCellPref.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.updateSimInfoField(subId, "wfc_ims_mode", 1)));
        imsCard.addView(UiHelper.createButtonRow(this, bModeWifiOnly, bModeWifiPref, bModeCellPref));

        imsCard.addView(UiHelper.createDivider(this));
        Button bAddApn = UiHelper.createTintedButton(this, "新增并应用自定义 APN", R.color.accent_blue_soft, R.color.accent_blue);
        bAddApn.setOnClickListener(v -> showAddApnDialog(targetSim));
        imsCard.addView(UiHelper.createButtonRow(this, bAddApn));
        contentContainer.addView(imsCard);
    }

    private void addSimSelector(LinearLayout parent) {
        if (snapshot.sims.isEmpty()) return;
        List<String> labels = new ArrayList<>();
        for (SimInfoRepository.SimSlotInfo s : snapshot.sims) {
            String shortLabel = s.slotIndex >= 0
                    ? ("卡" + (s.slotIndex + 1) + " · " + SimInfoRepository.nonEmpty(s.carrierName, s.simOperatorNumeric))
                    : s.displayLabel();
            labels.add(shortLabel);
        }
        int sel = Math.min(selectedSimPos, labels.size() - 1);
        parent.addView(UiHelper.createSegmentedControl(this, labels, sel, pos -> {
            if (selectedSimPos != pos) {
                selectedSimPos = pos;
                userSelectedSim = true;
                renderCurrentTab();
            }
        }));
    }

    // ==================== Tab 3: Network & IMS Diagnostics ====================

    private void renderDiagTab() {
        SimInfoRepository.SimSlotInfo sim = getSelectedSim();

        contentContainer.addView(UiHelper.createSectionHeader(this, "ePDG 隧道直连实测（本机卡槽）"));
        LinearLayout tunnelCard = UiHelper.createCard(this);
        addSimSelector(tunnelCard);

        EditText etCustomEpdg = UiHelper.createInput(this,
                "自定义 ePDG 域名或 IP（留空按 MCC/MNC 自动生成）",
                customEpdgText, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        tunnelCard.addView(etCustomEpdg);

        TextView tvTunnel = new TextView(this);
        tvTunnel.setText(lastTunnelLog);
        tvTunnel.setTextColor(getColor(R.color.text_mono));
        tvTunnel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvTunnel.setTextIsSelectable(true);
        tvTunnel.setTypeface(Typeface.MONOSPACE);
        tvTunnel.setBackground(UiHelper.roundedRect(getColor(R.color.bg_card_alt), 10, 0, this));
        int tPad = UiHelper.dp(this, 10);
        tvTunnel.setPadding(tPad, tPad, tPad, tPad);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tLp.topMargin = UiHelper.dp(this, 10);
        tvTunnel.setLayoutParams(tLp);

        Button bReadImsi = UiHelper.createButton(this, "测读 IMSI", R.color.bg_card_alt);
        bReadImsi.setOnClickListener(v -> {
            if (sim == null || sim.simRowId < 0) {
                Toast.makeText(this, "请先选择有效已插卡的卡槽", Toast.LENGTH_SHORT).show();
                return;
            }
            customEpdgText = etCustomEpdg.getText().toString().trim();
            tvTunnel.setText("正在通过 su 1001 读取 subId=" + sim.simRowId + " 的 IMSI...");
            executor.execute(() -> {
                String msg;
                try {
                    String imsi = SimAuthClient.getImsi(getApplicationContext(), sim.simRowId);
                    msg = "✓ 本机卡槽读取成功\nsubId=" + sim.simRowId + "\nIMSI=" + imsi;
                } catch (Exception e) {
                    msg = "✗ 读取失败: " + e.getMessage();
                }
                String finalMsg = msg;
                runOnUiThread(() -> {
                    lastTunnelLog = finalMsg;
                    tvTunnel.setText(finalMsg);
                });
            });
        });

        Button bRunTunnel = UiHelper.createButton(this, tunnelRunning ? "握手中..." : "拉起 ePDG", R.color.accent_blue);
        bRunTunnel.setEnabled(!tunnelRunning);
        bRunTunnel.setOnClickListener(v -> {
            if (sim == null || sim.simRowId < 0) {
                Toast.makeText(this, "请先选择有效已插卡的卡槽", Toast.LENGTH_SHORT).show();
                return;
            }
            if (tunnelRunning) return;
            tunnelRunning = true;
            bRunTunnel.setEnabled(false);
            bRunTunnel.setText("握手中...");
            customEpdgText = etCustomEpdg.getText().toString().trim();

            StringBuilder logBuf = new StringBuilder();
            lastTunnelLog = "开始 ePDG 隧道实测...";
            tvTunnel.setText(lastTunnelLog);

            String mcc = sim.getMcc();
            String mnc = sim.getMnc();
            int subId = sim.simRowId;
            String epdg = customEpdgText;
            executor.execute(() -> {
                IkeV2Client.Logger liveLogger = line -> {
                    logBuf.append(line).append('\n');
                    String txt = logBuf.toString();
                    runOnUiThread(() -> {
                        lastTunnelLog = txt;
                        tvTunnel.setText(txt);
                    });
                };
                IkeV2Client.TunnelTestResult res = IkeV2Client.testEpdgTunnel(
                        getApplicationContext(), subId, mcc, mnc, epdg, liveLogger);
                runOnUiThread(() -> {
                    tunnelRunning = false;
                    bRunTunnel.setEnabled(true);
                    bRunTunnel.setText("拉起 ePDG");
                    Toast.makeText(this, res.summary, Toast.LENGTH_LONG).show();
                });
            });
        });

        Button bCopyTunnel = UiHelper.createButton(this, "复制日志", R.color.bg_card_alt);
        bCopyTunnel.setOnClickListener(v -> copyText(lastTunnelLog, "已复制 ePDG 隧道测试日志"));

        tunnelCard.addView(UiHelper.createButtonRow(this, bReadImsi, bRunTunnel, bCopyTunnel));
        tunnelCard.addView(tvTunnel);
        contentContainer.addView(tunnelCard);

        contentContainer.addView(UiHelper.createSectionHeader(this, "ePDG 域名解析（VoWiFi 入口）"));
        LinearLayout dnsCard = UiHelper.createCard(this);
        Button bTestDns = UiHelper.createTintedButton(this, "检测选中卡 ePDG 域名解析",
                R.color.accent_blue_soft, R.color.accent_blue);
        bTestDns.setOnClickListener(v -> {
            String mcc = sim != null ? sim.getMcc() : "";
            String mnc = sim != null ? sim.getMnc() : "";
            executor.execute(() -> {
                SimInfoRepository.OpResult res = SimInfoRepository.testEpdgDns(mcc, mnc);
                runOnUiThread(() -> {
                    lastEpdgResult = res.message;
                    renderCurrentTab();
                });
            });
        });
        dnsCard.addView(UiHelper.createButtonRow(this, bTestDns));

        TextView tvDns = new TextView(this);
        tvDns.setText(lastEpdgResult);
        tvDns.setTextColor(getColor(R.color.text_mono));
        tvDns.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvDns.setTextIsSelectable(true);
        tvDns.setTypeface(Typeface.MONOSPACE);
        tvDns.setPadding(0, UiHelper.dp(this, 8), 0, 0);
        dnsCard.addView(tvDns);
        contentContainer.addView(dnsCard);

        contentContainer.addView(UiHelper.createSectionHeader(this, "系统 IMS / VoWiFi 实时日志"));
        LinearLayout logCard = UiHelper.createCard(this);

        Button bEnableLog = UiHelper.createButton(this, "开详细日志", R.color.bg_card_alt);
        bEnableLog.setOnClickListener(v -> runBgOp(() -> SimInfoRepository.setImsAdbLogsDisabled(false)));

        Button bFetchLog = UiHelper.createTintedButton(this, "抓取日志", R.color.accent_blue_soft, R.color.accent_blue);
        bFetchLog.setOnClickListener(v -> executor.execute(() -> {
            SimInfoRepository.OpResult res = SimInfoRepository.fetchImsLogs();
            runOnUiThread(() -> {
                lastImsLog = res.message;
                renderCurrentTab();
            });
        }));

        Button bCopyLog = UiHelper.createButton(this, "复制", R.color.bg_card_alt);
        bCopyLog.setOnClickListener(v -> copyText(lastImsLog, "已复制 IMS 日志"));

        logCard.addView(UiHelper.createButtonRow(this, bEnableLog, bFetchLog, bCopyLog));

        TextView tvLog = new TextView(this);
        tvLog.setText(lastImsLog);
        tvLog.setTextColor(getColor(R.color.text_secondary));
        tvLog.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvLog.setTextIsSelectable(true);
        tvLog.setTypeface(Typeface.MONOSPACE);
        tvLog.setPadding(0, UiHelper.dp(this, 8), 0, 0);
        logCard.addView(tvLog);
        contentContainer.addView(logCard);
    }

    // ==================== Actions & Dialogs ====================

    private SimInfoRepository.SimSlotInfo getSelectedSim() {
        if (snapshot.sims.isEmpty()) return null;
        if (selectedSimPos >= 0 && selectedSimPos < snapshot.sims.size()) {
            return snapshot.sims.get(selectedSimPos);
        }
        return snapshot.sims.get(0);
    }

    private void runBgOp(java.util.concurrent.Callable<SimInfoRepository.OpResult> task) {
        Toast.makeText(this, "正在执行...", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            SimInfoRepository.OpResult res;
            try {
                res = task.call();
            } catch (Exception e) {
                res = new SimInfoRepository.OpResult(false, e.getMessage());
            }
            SimInfoRepository.OpResult finalRes = res;
            runOnUiThread(() -> {
                Toast.makeText(this, finalRes.message, Toast.LENGTH_LONG).show();
                refreshSnapshot();
            });
        });
    }

    private void launchSystemTarget(Intent intent, String suComponent, String suAction) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            executor.execute(() -> {
                String cmd;
                if (suComponent != null) {
                    cmd = "am start -n " + suComponent;
                } else if (suAction != null) {
                    cmd = "am start -a " + suAction;
                } else {
                    cmd = "";
                }
                ShellExecutor.Result res = cmd.isEmpty()
                        ? new ShellExecutor.Result(-1, "", e.getMessage())
                        : ShellExecutor.runSu(cmd, 5);
                runOnUiThread(() -> {
                    if (!res.isSuccess()) {
                        Toast.makeText(this, "无法打开目标页面: " + res.combined(), Toast.LENGTH_LONG).show();
                    }
                });
            });
        }
    }

    private void launchApp(String pkg, String label) {
        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(launch);
        } else {
            Toast.makeText(this, "未安装 " + label + " (" + pkg + ")", Toast.LENGTH_SHORT).show();
        }
    }

    private void showAddApnDialog(SimInfoRepository.SimSlotInfo sim) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int p = UiHelper.dp(this, 16);
        form.setPadding(p, p / 2, p, p / 2);

        String defMcc = sim != null ? sim.getMcc() : "";
        String defMnc = sim != null ? sim.getMnc() : "";

        EditText etName = makeField(form, "名称 (如 Carrier Internet)", "");
        EditText etApn = makeField(form, "APN (如 internet)", "");
        EditText etMcc = makeField(form, "MCC (如 460 / 234)", defMcc);
        EditText etMnc = makeField(form, "MNC (如 00 / 15)", defMnc);
        EditText etUser = makeField(form, "用户名 (可选)", "");
        EditText etPass = makeField(form, "密码 (可选)", "");
        EditText etType = makeField(form, "APN 类型", "default,supl");
        EditText etProto = makeField(form, "协议 (IP / IPV6 / IPV4V6)", "IP");
        EditText etMmsc = makeField(form, "MMSC (可选)", "");
        EditText etProxy = makeField(form, "MMS 代理 (可选)", "");
        EditText etPort = makeField(form, "MMS 端口 (可选)", "");

        ScrollView sv = new ScrollView(this);
        sv.addView(form);

        new AlertDialog.Builder(this)
                .setTitle("新增并启用 APN")
                .setView(sv)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存并启用", (d, w) -> runBgOp(() -> SimInfoRepository.addAndSelectApn(
                        etName.getText().toString().trim(),
                        etApn.getText().toString().trim(),
                        etMcc.getText().toString().trim(),
                        etMnc.getText().toString().trim(),
                        etUser.getText().toString().trim(),
                        etPass.getText().toString().trim(),
                        etType.getText().toString().trim(),
                        etProto.getText().toString().trim(),
                        etMmsc.getText().toString().trim(),
                        etProxy.getText().toString().trim(),
                        etPort.getText().toString().trim()
                )))
                .show();
    }

    private EditText makeField(LinearLayout parent, String hint, String initial) {
        EditText et = UiHelper.createInput(this, hint, initial, InputType.TYPE_CLASS_TEXT);
        parent.addView(et);
        return et;
    }

    private void copyText(String text, String toastMsg) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("sim_toolbox", text));
            Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show();
        }
    }
}
