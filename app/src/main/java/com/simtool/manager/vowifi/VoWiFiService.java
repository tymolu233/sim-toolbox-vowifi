package com.simtool.manager.vowifi;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import com.simtool.manager.MainActivity;
import com.simtool.manager.R;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground service maintaining ePDG ESP tunnel + IMS SIP registration for Wi-Fi SMS.
 */
public final class VoWiFiService extends Service {

    public static final String ACTION_START = "com.simtool.manager.vowifi.START";
    public static final String ACTION_STOP = "com.simtool.manager.vowifi.STOP";
    public static final String EXTRA_SUB_ID = "sub_id";
    public static final String EXTRA_MCC = "mcc";
    public static final String EXTRA_MNC = "mnc";
    public static final String EXTRA_EPDG = "epdg";
    public static final String EXTRA_OPEN_TAB = "open_tab";
    public static final String EXTRA_DEBUG_LOGCAT = "debug_logcat";
    public static final String EXTRA_AUTH_STRATEGY = "auth_strategy";
    private static volatile boolean debugLogcat = false;

    private static final String CH_STATUS = "vowifi_status";
    private static final String CH_SMS = "vowifi_sms";
    private static final String CH_CALL = "vowifi_call";
    private static final int NOTIF_ID = 1001;
    private static final int NOTIF_CALL_ID = 1002;

    public interface UiListener {
        void onStateChanged();
    }

    public static volatile String stateLabel = "未连接";
    public static volatile boolean isOnline = false;
    public static volatile boolean isConnecting = false;
    public static volatile String ownNumber = "";
    public static volatile String tunnelIp = "";
    public static volatile String pcscfIp = "";
    public static volatile String learnedSmsc = "";

    public static volatile ImsCallSession.State callState = ImsCallSession.State.IDLE;
    public static volatile String callPeer = "";
    public static volatile String callStatusText = "";
    public static volatile String callCodec = "";
    public static volatile String callRtpStats = "";
    public static volatile long callConnectedAtMs = 0L;
    public static volatile boolean callMuted = false;
    public static volatile boolean callSpeaker = false;
    public static volatile boolean callRecording = false;
    public static volatile String callRecordFile = "";

    private static final StringBuilder LOG_BUF = new StringBuilder();
    private static volatile UiListener uiListener;
    private static volatile VoWiFiService instance;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private EspTunnel tunnel;
    private ImsSipClient sipClient;

    public static void setUiListener(UiListener l) {
        uiListener = l;
    }

    public static String getLogText() {
        synchronized (LOG_BUF) {
            return LOG_BUF.length() == 0
                    ? "点击「启动 Wi-Fi Calling 在线」即可连接 ePDG + IMS 收发纯 Wi-Fi 短信。"
                    : LOG_BUF.toString();
        }
    }

    public static void sendSmsAsync(Context ctx, String recipient, String smsc, String text,
                                    java.util.function.Consumer<String> onResult) {
        VoWiFiService svc = instance;
        if (svc == null || svc.sipClient == null || !isOnline) {
            onResult.accept("请先启动 Wi-Fi Calling 并等待 IMS 注册成功");
            return;
        }
        svc.executor.execute(() -> {
            try {
                svc.sipClient.sendSms(recipient, smsc, text);
                SmsStore.add(ctx, new SmsStore.SmsItem(false, recipient, SmsStore.nowString(), text));
                notifyUi();
                onResult.accept("已发送短信给 " + recipient);
            } catch (Exception e) {
                appendLog("✗ 发送失败: " + e.getMessage());
                onResult.accept("发送失败: " + e.getMessage());
            }
        });
    }

    public static void dialAsync(String number, java.util.function.Consumer<String> onError) {
        VoWiFiService svc = instance;
        if (svc == null || svc.sipClient == null || !isOnline) {
            if (onError != null) onError.accept("请先启动 Wi-Fi Calling 并等待 IMS 注册在线");
            return;
        }
        svc.executor.execute(() -> {
            try {
                svc.sipClient.dial(number);
            } catch (Exception e) {
                appendLog("✗ 拨号失败: " + e.getMessage());
                if (onError != null) onError.accept("拨号失败: " + e.getMessage());
            }
        });
    }

    public static void answerCall() {
        VoWiFiService svc = instance;
        if (svc != null && svc.sipClient != null) {
            svc.sipClient.answerCall();
        }
    }

    public static void hangupCall() {
        VoWiFiService svc = instance;
        if (svc != null && svc.sipClient != null) {
            svc.sipClient.hangupCall();
        }
    }

    public static void toggleMute() {
        VoWiFiService svc = instance;
        if (svc != null && svc.sipClient != null) {
            svc.sipClient.setCallMuted(!callMuted);
        }
    }

    public static void toggleSpeaker() {
        VoWiFiService svc = instance;
        if (svc != null && svc.sipClient != null) {
            svc.sipClient.setCallSpeaker(!callSpeaker);
        }
    }

    public static void sendDtmf(char digit) {
        VoWiFiService svc = instance;
        if (svc != null && svc.sipClient != null) {
            svc.sipClient.sendCallDtmf(digit);
        }
    }

    public static void refreshCallStats() {
        VoWiFiService svc = instance;
        if (svc != null && svc.sipClient != null) {
            ImsCallSession c = svc.sipClient.getActiveCall();
            if (c != null) {
                callCodec = c.getCodecLabel();
                callRtpStats = c.getRtpStats();
                callRecording = c.isRecording();
                callRecordFile = c.getRecordingFileName();
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createChannels();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            disconnect("用户手动断开");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(intent.getAction())) {
            int subId = intent.getIntExtra(EXTRA_SUB_ID, 1);
            // Debug switches (only set explicitly, e.g. via `am start-foreground-service --ei auth_strategy 2`).
            debugLogcat = intent.getBooleanExtra(EXTRA_DEBUG_LOGCAT, false);
            SimAuthClient.setForcedStrategy(intent.getIntExtra(EXTRA_AUTH_STRATEGY, -1));
            String mcc = intent.getStringExtra(EXTRA_MCC);
            String mnc = intent.getStringExtra(EXTRA_MNC);
            String epdg = intent.getStringExtra(EXTRA_EPDG);
            Notification notif = buildStatusNotif("正在建立 ePDG 隧道与 IMS 注册...");
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, notif);
            }
            connectAsync(subId, mcc, mnc, epdg);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        disconnect("服务已停止");
        executor.shutdownNow();
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void connectAsync(int subId, String mcc, String mnc, String epdg) {
        if (isConnecting) return;
        disconnectSilent();
        synchronized (LOG_BUF) {
            LOG_BUF.setLength(0);
        }
        isConnecting = true;
        isOnline = false;
        stateLabel = "正在连接...";
        ownNumber = "";
        tunnelIp = "";
        pcscfIp = "";
        notifyUi();

        executor.execute(() -> {
            try {
                IkeV2Client.IkeSession session = IkeV2Client.establishTunnel(
                        this, subId, mcc, mnc, epdg, VoWiFiService::appendLog);
                tunnelIp = session.tunnelResult.assignedIp4.isEmpty()
                        ? "" : session.tunnelResult.assignedIp4.get(0);
                pcscfIp = session.tunnelResult.pcscfIp4.isEmpty()
                        ? "" : session.tunnelResult.pcscfIp4.get(0);

                final ImsSipClient[] holder = new ImsSipClient[1];
                tunnel = new EspTunnel(session, VoWiFiService::appendLog, new EspTunnel.SipDatagramListener() {
                    @Override
                    public void onSipDatagram(String srcIp, int srcPort, int dstPort, byte[] payload, boolean gmProtected) {
                        if (holder[0] != null) holder[0].onSipDatagram(srcIp, srcPort, dstPort, payload, gmProtected);
                    }

                    @Override
                    public void onTunnelClosed(String reason) {
                        if (holder[0] != null) holder[0].onTunnelClosed(reason);
                    }
                });
                tunnel.start();

                sipClient = new ImsSipClient(this, subId, session, tunnel, VoWiFiService::appendLog, new ImsSipClient.Events() {
                    @Override
                    public void onRegistered(String num, String routes) {
                        if (sipClient != null && !sipClient.getLearnedSmsc().isEmpty()) {
                            learnedSmsc = sipClient.getLearnedSmsc();
                        }
                        isConnecting = false;
                        isOnline = true;
                        ownNumber = num;
                        stateLabel = "IMS 在线（可收发 Wi-Fi 短信）";
                        updateNotif("IMS 在线: " + num + " (" + tunnelIp + ")");
                        notifyUi();
                    }

                    @Override
                    public void onIncomingSms(SmsPduCodec.DecodedSms sms) {
                        if (!sms.smsc.isEmpty()) learnedSmsc = sms.smsc;
                        String ts = sms.timestamp.isEmpty() ? SmsStore.nowString() : sms.timestamp;
                        SmsStore.add(VoWiFiService.this, new SmsStore.SmsItem(true, sms.sender, ts, sms.text));
                        postSmsNotif(sms.sender, sms.text);
                        notifyUi();
                    }

                    @Override
                    public void onCallStateChanged(ImsCallSession call) {
                        callState = call.getState();
                        callPeer = call.getPeerDisplay();
                        callStatusText = call.getStatusText();
                        callCodec = call.getCodecLabel();
                        callRtpStats = call.getRtpStats();
                        callConnectedAtMs = call.getConnectedAtMs();
                        callMuted = call.isMuted();
                        callSpeaker = call.isSpeaker();
                        callRecording = call.isRecording();
                        callRecordFile = call.getRecordingFileName();
                        if (callState == ImsCallSession.State.INCOMING) {
                            postIncomingCallNotif(callPeer);
                        } else if (callState == ImsCallSession.State.ENDED
                                || callState == ImsCallSession.State.IDLE
                                || callState == ImsCallSession.State.CONNECTED) {
                            cancelCallNotif();
                        }
                        notifyUi();
                    }

                    @Override
                    public void onDisconnected(String reason) {
                        isOnline = false;
                        isConnecting = false;
                        stateLabel = "已断开: " + reason;
                        notifyUi();
                    }
                });
                holder[0] = sipClient;
                sipClient.register();
            } catch (Exception e) {
                appendLog("✗ 连接失败: " + e.getMessage());
                isConnecting = false;
                isOnline = false;
                stateLabel = "连接失败: " + e.getMessage();
                disconnectSilent();
                updateNotif("Wi-Fi Calling 连接失败");
                notifyUi();
            }
        });
    }

    private void disconnect(String reason) {
        appendLog("• " + reason);
        disconnectSilent();
        isConnecting = false;
        isOnline = false;
        stateLabel = reason;
        notifyUi();
    }

    private void disconnectSilent() {
        cancelCallNotif();
        callState = ImsCallSession.State.IDLE;
        callPeer = "";
        callStatusText = "";
        callCodec = "";
        callRtpStats = "";
        callConnectedAtMs = 0L;
        callMuted = false;
        callSpeaker = false;
        callRecording = false;
        callRecordFile = "";
        if (sipClient != null) {
            try { sipClient.stop(); } catch (Exception ignored) {}
            sipClient = null;
        }
        if (tunnel != null) {
            try { tunnel.stop(); } catch (Exception ignored) {}
            tunnel = null;
        }
    }

    private static void appendLog(String line) {
        if (debugLogcat) {
            android.util.Log.i("SimToolVoWiFi", line);
        }
        synchronized (LOG_BUF) {
            LOG_BUF.append(line).append('\n');
            if (LOG_BUF.length() > 16000) {
                LOG_BUF.delete(0, LOG_BUF.length() - 12000);
            }
        }
        notifyUi();
    }

    private static void notifyUi() {
        UiListener l = uiListener;
        if (l != null) {
            l.onStateChanged();
        }
    }

    private void createChannels() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(new NotificationChannel(
                        CH_STATUS, "Wi-Fi Calling 连接状态", NotificationManager.IMPORTANCE_LOW));
                nm.createNotificationChannel(new NotificationChannel(
                        CH_SMS, "Wi-Fi Calling 短信通知", NotificationManager.IMPORTANCE_HIGH));
                NotificationChannel callCh = new NotificationChannel(
                        CH_CALL, "Wi-Fi Calling 来电提醒", NotificationManager.IMPORTANCE_HIGH);
                callCh.enableVibration(true);
                nm.createNotificationChannel(callCh);
            }
        }
    }

    private void postIncomingCallNotif(String peer) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        Intent intent = new Intent(this, MainActivity.class);
        intent.putExtra(EXTRA_OPEN_TAB, 1);
        intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 2, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CH_CALL)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("Wi-Fi Calling 来电")
                .setContentText("来自 " + peer + "，点击接听或拒接")
                .setContentIntent(pi)
                .setOngoing(true)
                .setAutoCancel(true)
                .build();
        nm.notify(NOTIF_CALL_ID, n);
    }

    private void cancelCallNotif() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.cancel(NOTIF_CALL_ID);
        }
    }

    private Notification buildStatusNotif(String text) {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CH_STATUS)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("SIM 工具箱 · Wi-Fi Calling")
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void updateNotif(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildStatusNotif(text));
        }
    }

    private void postSmsNotif(String sender, String body) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        PendingIntent pi = PendingIntent.getActivity(this, 1,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CH_SMS)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("Wi-Fi 短信 · " + sender)
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        nm.notify((int) (System.currentTimeMillis() & 0x7FFF) + 2000, n);
    }
}
