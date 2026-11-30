package com.simtool.manager;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Collects SIM/IMS/APN/network state and applies Root/system settings.
 */
public final class SimInfoRepository {

    public static final class ApnInfo {
        public String id = "";
        public String name = "";
        public String apn = "";
        public String numeric = "";
        public String type = "";
        public String protocol = "";
        public String roamingProtocol = "";
        public String proxy = "";
        public String port = "";

        public boolean isEmpty() {
            return apn.isEmpty() && name.isEmpty();
        }
    }

    public static final class SimSlotInfo {
        public int slotIndex = -1;     // 0-based physical slot index, -1 if detached/eUICC history
        public int simRowId = -1;      // content://telephony/siminfo _id (= subId)
        public String iccId = "";
        public String simState = "";
        public String carrierName = "";
        public String simOperatorNumeric = "";
        public String simCountry = "";
        public String networkOperatorName = "";
        public String networkOperatorNumeric = "";
        public String networkType = "";
        public boolean isRoaming = false;
        public String voiceRegState = "";
        public String dataRegState = "";
        public String signalSummary = "";
        public String cellSummary = "";
        public int volteVtEnabled = -1;
        public int wfcImsEnabled = -1;
        public int wfcImsMode = -1;
        public int wfcRoamingEnabled = -1;
        public int wfcRoamingMode = -1;
        public int dataRoaming = -1;
        public int preferredNetworkMode = -1;
        public String carrierVolteAvail = "";
        public String carrierWfcAvail = "";
        public String carrierWfcRoamingAvail = "";
        public boolean liveVolteRegistered = false;
        public boolean liveVowifiRegistered = false;
        public String imsRegTech = "未知";
        public String liveImsDetail = "";
        public ApnInfo preferApn = new ApnInfo();

        public String getMcc() {
            if (simOperatorNumeric.length() >= 3) {
                return simOperatorNumeric.substring(0, 3);
            }
            return "";
        }

        public String getMnc() {
            if (simOperatorNumeric.length() > 3) {
                return simOperatorNumeric.substring(3);
            }
            return "";
        }

        public String displayLabel() {
            String title = slotIndex >= 0 ? ("卡槽 " + (slotIndex + 1)) : "历史/未插槽";
            if (!carrierName.isEmpty()) {
                title += " · " + carrierName;
            }
            if (simRowId >= 0) {
                title += " (subId=" + simRowId + ")";
            }
            return title;
        }
    }

    public static final class DeviceSnapshot {
        public boolean rootAvailable = false;
    /** Non-empty ("shell"/"root"/"uid N") when Shizuku is running and authorized. */
    public String shizukuIdentity = "";
        public boolean hasPhonePermission = false;
        public String deviceModel = Build.MODEL + " (Android " + Build.VERSION.RELEASE + " / SDK " + Build.VERSION.SDK_INT + ")";
        public String selinuxMode = "未知";
        public String oemRegion = "";
        public String wifiSummary = "未连接";
        public int mobileDataEnabled = -1;
        public int airplaneModeOn = 0;
        public int globalDataRoaming = -1;
        public String dbgVolteOvr = "";
        public String dbgVtOvr = "";
        public String dbgWfcOvr = "";
        public String imsVolteEnable = "";
        public String imsDisableAdbLogs = "";
        public int ipsecSaCount = 0;
        public List<String> imsProcesses = new ArrayList<>();
        public ApnInfo activePreferApn = new ApnInfo();
        public List<SimSlotInfo> sims = new ArrayList<>();
        public String errorNote = "";
    }

    public static final class OpResult {
        public final boolean ok;
        public final String message;

        public OpResult(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }
    }

    private SimInfoRepository() {}

    public static DeviceSnapshot collectSnapshot(Context context) {
        DeviceSnapshot snap = new DeviceSnapshot();
        snap.rootAvailable = ShellExecutor.isRootAvailable();
        snap.shizukuIdentity = ShizukuShell.isReady() ? ShizukuShell.describeIdentity() : "";
        boolean privileged = snap.rootAvailable || !snap.shizukuIdentity.isEmpty();
        snap.hasPhonePermission = context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                == PackageManager.PERMISSION_GRANTED;

        snap.airplaneModeOn = readGlobalInt(context, Settings.Global.AIRPLANE_MODE_ON, 0);
        // data_roaming is blocked for targetSdk > 32 on newer Android; a thrown
        // SecurityException here used to kill the process during startup.
        snap.globalDataRoaming = readGlobalInt(context, Settings.Global.DATA_ROAMING, -1);
        snap.mobileDataEnabled = readGlobalInt(context, "mobile_data", -1);
        snap.wifiSummary = getLocalWifiSummary();

        Map<Integer, SubscriptionInfo> subById = new HashMap<>();
        Map<Integer, SubscriptionInfo> subBySlot = new HashMap<>();
        int slotCount = 2;
        TelephonyManager tm = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
        if (tm != null) {
            try {
                int pc = tm.getPhoneCount();
                if (pc > 0) slotCount = pc;
                if (snap.hasPhonePermission && snap.mobileDataEnabled < 0) {
                    snap.mobileDataEnabled = tm.isDataEnabled() ? 1 : 0;
                }
            } catch (SecurityException ignored) {
            }
        }
        SubscriptionManager sm = (SubscriptionManager) context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
        if (sm != null && snap.hasPhonePermission) {
            try {
                List<SubscriptionInfo> list = sm.getActiveSubscriptionInfoList();
                if (list != null) {
                    for (SubscriptionInfo info : list) {
                        subById.put(info.getSubscriptionId(), info);
                        subBySlot.put(info.getSimSlotIndex(), info);
                    }
                }
            } catch (SecurityException ignored) {
            }
        }

        if (!privileged) {
            buildNonRootSnapshot(snap, slotCount, subBySlot);
            return snap;
        }

        String script = ""
                + "echo '===ENFORCE==='\n"
                + "getenforce 2>/dev/null\n"
                + "echo '===SETTINGS==='\n"
                + "echo mobile_data=$(settings get global mobile_data 2>/dev/null)\n"
                + "echo airplane_mode_on=$(settings get global airplane_mode_on 2>/dev/null)\n"
                + "echo data_roaming=$(settings get global data_roaming 2>/dev/null)\n"
                + "echo '===PROPS==='\n"
                + "getprop | grep -iE 'gsm\\.(sim|operator|network)|persist\\.dbg\\.|persist\\.vendor\\.ims|persist\\.sys\\.oem\\.region|persist\\.radio\\.dds'\n"
                + "echo '===SIMINFO==='\n"
                + "content query --uri content://telephony/siminfo --projection _id:sim_id:icc_id:display_name:mcc_string:mnc_string:data_roaming:volte_vt_enabled:wfc_ims_enabled:wfc_ims_mode:wfc_ims_roaming_enabled:wfc_ims_roaming_mode 2>/dev/null\n"
                + "echo '===PREFERAPN==='\n"
                + "content query --uri content://telephony/carriers/preferapn --projection _id:name:apn:numeric:type:protocol:roaming_protocol:proxy:port 2>/dev/null\n"
                + "echo '===IMSPROCS==='\n"
                + "ps -A 2>/dev/null | grep -iE 'imsqmidaemon|imsdatadaemon|imsrcsd|ims_rtp_daemon|org\\.codeaurora\\.ims'\n"
                + "echo '===CARRIERCFG==='\n"
                + "dumpsys carrier_config 2>/dev/null | grep -E 'CarrierConfig for|subId|carrier_volte_available_bool|carrier_wfc_ims_available_bool|carrier_default_wfc_ims_enabled_bool|carrier_default_wfc_ims_roaming_enabled_bool|editable_wfc_roaming_mode_bool|mOverrideConfigs'\n"
                + "echo '===REGISTRY==='\n"
                + "dumpsys telephony.registry 2>/dev/null | grep -E 'Phone Id=|mServiceState=|mSignalStrength=|mDataConnectionState='\n"
                + "echo '===PHONEIMS==='\n"
                + "dumpsys phone 2>/dev/null | grep -iE 'Phone Id=|mPhoneId=|isImsRegistered|isVolte|isWifiCalling|mImsRegistrationTech|isWfc|VoWifi|mIsIwlanPreferred'\n"
                + "echo '===RADIOWFC==='\n"
                + "logcat -b radio -d 2>/dev/null | grep -iE 'VoLTE =|handleFeatureCapabilityChanged|isWifiCallingEnabled|isOnWfc|getImsRegistrationTechnology' | tail -n 40\n"
                + "echo '===XFRM==='\n"
                + "ip xfrm state 2>/dev/null | grep -c '^src '\n"
                + "echo '===PREFNET==='\n"
                + "settings list global 2>/dev/null | grep -E '^preferred_network_mode|^data_roaming'\n";

        ShellExecutor.Result res = ShellExecutor.runSu(script, 10);
        if (!res.isSuccess() && res.stdout.isEmpty()) {
            snap.errorNote = "su 执行失败: " + res.combined();
            buildNonRootSnapshot(snap, slotCount, subBySlot);
            return snap;
        }

        Map<String, String> sections = splitSections(res.stdout);
        String enforce = sections.getOrDefault("ENFORCE", "").trim();
        if (!enforce.isEmpty()) snap.selinuxMode = enforce;

        parseSettingsSection(sections.getOrDefault("SETTINGS", ""), snap);
        Map<String, String> props = parseProps(sections.getOrDefault("PROPS", ""));
        snap.oemRegion = props.getOrDefault("persist.sys.oem.region", "");
        snap.dbgVolteOvr = props.getOrDefault("persist.dbg.volte_avail_ovr", "");
        snap.dbgVtOvr = props.getOrDefault("persist.dbg.vt_avail_ovr", "");
        snap.dbgWfcOvr = props.getOrDefault("persist.dbg.wfc_avail_ovr", "");
        snap.imsVolteEnable = props.getOrDefault("persist.dbg.ims_volte_enable", "");
        snap.imsDisableAdbLogs = props.getOrDefault("persist.vendor.ims.disableADBLogs", "");

        snap.imsProcesses = parseImsProcesses(sections.getOrDefault("IMSPROCS", ""));
        snap.activePreferApn = parsePreferApn(sections.getOrDefault("PREFERAPN", ""));
        snap.ipsecSaCount = Math.max(0, parseIntSafe(sections.getOrDefault("XFRM", "").trim(), 0));

        Map<Integer, Map<String, String>> simRowsBySlot = new HashMap<>();
        List<Map<String, String>> detachedRows = new ArrayList<>();
        for (Map<String, String> row : parseContentRows(sections.getOrDefault("SIMINFO", ""))) {
            int simId = parseIntSafe(row.get("sim_id"), -1);
            if (simId >= 0) {
                simRowsBySlot.put(simId, row);
            } else {
                detachedRows.add(row);
            }
        }

        Map<String, String> prefNetGlobals = parseKeyValues(sections.getOrDefault("PREFNET", ""));
        Map<Integer, String[]> registryByPhone = parseRegistry(sections.getOrDefault("REGISTRY", ""));
        Map<Integer, Map<String, String>> carrierCfgBySub = parseCarrierConfig(sections.getOrDefault("CARRIERCFG", ""));
        Map<Integer, Map<String, String>> phoneImsBySlot = parsePhoneIms(sections.getOrDefault("PHONEIMS", ""));
        Map<Integer, Map<String, String>> radioWfcBySlot = parseRadioWfc(sections.getOrDefault("RADIOWFC", ""));

        String[] simStates = splitCsv(props.get("gsm.sim.state"), slotCount);
        String[] simNums = splitCsv(props.get("gsm.sim.operator.numeric"), slotCount);
        String[] simAlphas = splitCsv(props.get("gsm.sim.operator.alpha"), slotCount);
        String[] simCountries = splitCsv(props.get("gsm.sim.operator.iso-country"), slotCount);
        String[] opNums = splitCsv(props.get("gsm.operator.numeric"), slotCount);
        String[] opAlphas = splitCsv(props.get("gsm.operator.alpha"), slotCount);
        String[] opRoam = splitCsv(props.get("gsm.operator.isroaming"), slotCount);
        String[] netTypes = splitCsv(props.get("gsm.network.type"), slotCount);

        for (int slot = 0; slot < slotCount; slot++) {
            SimSlotInfo s = new SimSlotInfo();
            s.slotIndex = slot;
            s.simState = simStates[slot];
            s.simOperatorNumeric = simNums[slot];
            s.carrierName = simAlphas[slot];
            s.simCountry = simCountries[slot];
            s.networkOperatorNumeric = opNums[slot];
            s.networkOperatorName = opAlphas[slot];
            s.isRoaming = "true".equalsIgnoreCase(opRoam[slot]);
            s.networkType = netTypes[slot];

            SubscriptionInfo subInfo = subBySlot.get(slot);
            if (subInfo != null) {
                s.simRowId = subInfo.getSubscriptionId();
                if (s.carrierName.isEmpty() && subInfo.getDisplayName() != null) {
                    s.carrierName = subInfo.getDisplayName().toString();
                }
                if (s.iccId.isEmpty() && subInfo.getIccId() != null) {
                    s.iccId = subInfo.getIccId();
                }
            }

            Map<String, String> row = simRowsBySlot.get(slot);
            if (row != null) {
                s.simRowId = parseIntSafe(row.get("_id"), s.simRowId);
                s.iccId = nonEmpty(row.get("icc_id"), s.iccId);
                s.carrierName = nonEmpty(row.get("display_name"), s.carrierName);
                String mcc = row.getOrDefault("mcc_string", "");
                String mnc = row.getOrDefault("mnc_string", "");
                if (s.simOperatorNumeric.isEmpty() && !mcc.isEmpty()) {
                    s.simOperatorNumeric = mcc + mnc;
                }
                s.dataRoaming = parseIntSafe(row.get("data_roaming"), -1);
                s.volteVtEnabled = parseIntSafe(row.get("volte_vt_enabled"), -1);
                s.wfcImsEnabled = parseIntSafe(row.get("wfc_ims_enabled"), -1);
                s.wfcImsMode = parseIntSafe(row.get("wfc_ims_mode"), -1);
                s.wfcRoamingEnabled = parseIntSafe(row.get("wfc_ims_roaming_enabled"), -1);
                s.wfcRoamingMode = parseIntSafe(row.get("wfc_ims_roaming_mode"), -1);
            }

            if (s.simRowId >= 0) {
                s.preferredNetworkMode = parseIntSafe(
                        prefNetGlobals.get("preferred_network_mode" + s.simRowId), -1);
                if (s.dataRoaming < 0) {
                    s.dataRoaming = parseIntSafe(prefNetGlobals.get("data_roaming" + s.simRowId), -1);
                }
                Map<String, String> cfg = carrierCfgBySub.get(s.simRowId);
                if (cfg != null) {
                    s.carrierVolteAvail = cfg.getOrDefault("carrier_volte_available_bool", "");
                    s.carrierWfcAvail = cfg.getOrDefault("carrier_wfc_ims_available_bool", "");
                    s.carrierWfcRoamingAvail = cfg.getOrDefault("carrier_default_wfc_ims_roaming_enabled_bool", "");
                }
            }

            String[] reg = registryByPhone.get(slot);
            String regIwlan = "";
            if (reg != null) {
                s.voiceRegState = reg[0];
                s.dataRegState = reg[1];
                s.signalSummary = reg[2];
                s.cellSummary = reg[3];
                if (reg.length > 4) regIwlan = reg[4];
            }
            applyLiveImsState(s, regIwlan, phoneImsBySlot.get(slot), radioWfcBySlot.get(slot), snap.ipsecSaCount);

            if (!s.simOperatorNumeric.isEmpty()
                    && s.simOperatorNumeric.equals(snap.activePreferApn.numeric)) {
                s.preferApn = snap.activePreferApn;
            } else if (slot == 1 && !snap.activePreferApn.isEmpty() && s.preferApn.isEmpty()) {
                s.preferApn = snap.activePreferApn;
            }
            snap.sims.add(s);
        }

        for (Map<String, String> row : detachedRows) {
            SimSlotInfo hist = new SimSlotInfo();
            hist.slotIndex = -1;
            hist.simRowId = parseIntSafe(row.get("_id"), -1);
            hist.iccId = row.getOrDefault("icc_id", "");
            hist.carrierName = row.getOrDefault("display_name", "");
            hist.simOperatorNumeric = row.getOrDefault("mcc_string", "") + row.getOrDefault("mnc_string", "");
            hist.simState = "NOT_INSERTED";
            hist.volteVtEnabled = parseIntSafe(row.get("volte_vt_enabled"), -1);
            hist.wfcImsEnabled = parseIntSafe(row.get("wfc_ims_enabled"), -1);
            hist.wfcImsMode = parseIntSafe(row.get("wfc_ims_mode"), -1);
            hist.wfcRoamingEnabled = parseIntSafe(row.get("wfc_ims_roaming_enabled"), -1);
            hist.wfcRoamingMode = parseIntSafe(row.get("wfc_ims_roaming_mode"), -1);
            snap.sims.add(hist);
        }

        return snap;
    }

    private static void buildNonRootSnapshot(DeviceSnapshot snap, int slotCount, Map<Integer, SubscriptionInfo> subBySlot) {
        ShellExecutor.Result propRes = ShellExecutor.runSh("getprop | grep -iE 'gsm\\.|persist\\.dbg\\.|persist\\.sys\\.oem\\.region'", 3);
        Map<String, String> props = parseProps(propRes.stdout);
        snap.oemRegion = props.getOrDefault("persist.sys.oem.region", "");
        snap.dbgVolteOvr = props.getOrDefault("persist.dbg.volte_avail_ovr", "");
        snap.dbgVtOvr = props.getOrDefault("persist.dbg.vt_avail_ovr", "");
        snap.dbgWfcOvr = props.getOrDefault("persist.dbg.wfc_avail_ovr", "");

        String[] simStates = splitCsv(props.get("gsm.sim.state"), slotCount);
        String[] simNums = splitCsv(props.get("gsm.sim.operator.numeric"), slotCount);
        String[] simAlphas = splitCsv(props.get("gsm.sim.operator.alpha"), slotCount);
        String[] opAlphas = splitCsv(props.get("gsm.operator.alpha"), slotCount);
        String[] opNums = splitCsv(props.get("gsm.operator.numeric"), slotCount);
        String[] netTypes = splitCsv(props.get("gsm.network.type"), slotCount);

        for (int i = 0; i < slotCount; i++) {
            SimSlotInfo s = new SimSlotInfo();
            s.slotIndex = i;
            s.simState = simStates[i];
            s.simOperatorNumeric = simNums[i];
            s.carrierName = simAlphas[i];
            s.networkOperatorName = opAlphas[i];
            s.networkOperatorNumeric = opNums[i];
            s.networkType = netTypes[i];
            SubscriptionInfo info = subBySlot.get(i);
            if (info != null) {
                s.simRowId = info.getSubscriptionId();
                if (s.carrierName.isEmpty() && info.getDisplayName() != null) {
                    s.carrierName = info.getDisplayName().toString();
                }
            }
            snap.sims.add(s);
        }
    }

    // ==================== Root Write Operations ====================

    public static OpResult setMobileDataEnabled(boolean enabled) {
        return execSuOp(enabled ? "svc data enable" : "svc data disable",
                enabled ? "已开启移动数据" : "已关闭移动数据");
    }

    public static OpResult setAirplaneMode(boolean enabled) {
        String cmd = "cmd connectivity airplane-mode " + (enabled ? "enable" : "disable");
        return execSuOp(cmd, enabled ? "已开启飞行模式" : "已关闭飞行模式");
    }

    public static OpResult cycleAirplaneMode() {
        String cmd = "cmd connectivity airplane-mode enable && sleep 3 && cmd connectivity airplane-mode disable";
        return execSuOp(cmd, "已开关一次飞行模式重搜网");
    }

    public static OpResult setDataRoaming(int subId, boolean enabled) {
        String val = enabled ? "1" : "0";
        StringBuilder cmd = new StringBuilder();
        cmd.append("settings put global data_roaming ").append(val);
        if (subId >= 0) {
            cmd.append(" && settings put global data_roaming").append(subId).append(" ").append(val);
            cmd.append(" && content update --uri content://telephony/siminfo --where \"_id=").append(subId)
                    .append("\" --bind data_roaming:i:").append(val);
        }
        return execSuOp(cmd.toString(), enabled ? "已开启数据漫游" : "已关闭数据漫游");
    }

    public static OpResult setPreferredNetworkMode(int subId, int mode) {
        if (subId < 0) {
            return new OpResult(false, "当前卡槽无有效 subId，无法设置首选网络制式");
        }
        String cmd = "settings put global preferred_network_mode" + subId + " " + mode
                + " && settings put global preferred_network_mode " + mode;
        return execSuOp(cmd, "已设置 preferred_network_mode" + subId + " = " + mode + "（如未生效可开关一次飞行模式）");
    }

    public static OpResult enableImsDebugOverrides() {
        String cmd = "setprop persist.dbg.volte_avail_ovr 1"
                + " && setprop persist.dbg.vt_avail_ovr 1"
                + " && setprop persist.dbg.wfc_avail_ovr 1"
                + " && setprop persist.dbg.ims_volte_enable 1";
        return execSuOp(cmd, "已写入 persist.dbg.* IMS 覆盖开关 = 1");
    }

    public static OpResult setImsAdbLogsDisabled(boolean disabled) {
        String v = disabled ? "1" : "0";
        return execSuOp("setprop persist.vendor.ims.disableADBLogs " + v,
                disabled ? "已关闭 IMS ADB 日志" : "已开启 IMS 详细 ADB 日志");
    }

    public static OpResult updateSimInfoField(int simRowId, String column, int value) {
        if (simRowId < 0) {
            return new OpResult(false, "无效的 SIM subId");
        }
        String cmd = String.format(Locale.US,
                "content update --uri content://telephony/siminfo --where \"_id=%d\" --bind %s:i:%d",
                simRowId, column, value);
        return execSuOp(cmd, "已更新 siminfo._id=" + simRowId + " 的 " + column + " = " + value);
    }

    public static OpResult addAndSelectApn(String name, String apn, String mcc, String mnc,
                                           String user, String password, String type,
                                           String protocol, String mmsc, String mmsProxy, String mmsPort) {
        if (name.isEmpty() || apn.isEmpty() || mcc.isEmpty() || mnc.isEmpty()) {
            return new OpResult(false, "名称、APN、MCC、MNC 不能为空");
        }
        String numeric = mcc + mnc;
        StringBuilder sb = new StringBuilder();
        sb.append("content insert --uri content://telephony/carriers")
                .append(" --bind name:s:").append(shQuote(name))
                .append(" --bind apn:s:").append(shQuote(apn))
                .append(" --bind mcc:s:").append(shQuote(mcc))
                .append(" --bind mnc:s:").append(shQuote(mnc))
                .append(" --bind numeric:s:").append(shQuote(numeric))
                .append(" --bind type:s:").append(shQuote(type.isEmpty() ? "default,supl" : type))
                .append(" --bind protocol:s:").append(shQuote(protocol.isEmpty() ? "IP" : protocol))
                .append(" --bind roaming_protocol:s:").append(shQuote(protocol.isEmpty() ? "IP" : protocol));
        if (!user.isEmpty()) sb.append(" --bind user:s:").append(shQuote(user));
        if (!password.isEmpty()) sb.append(" --bind password:s:").append(shQuote(password));
        if (!mmsc.isEmpty()) sb.append(" --bind mmsc:s:").append(shQuote(mmsc));
        if (!mmsProxy.isEmpty()) sb.append(" --bind mmsproxy:s:").append(shQuote(mmsProxy));
        if (!mmsPort.isEmpty()) sb.append(" --bind mmsport:s:").append(shQuote(mmsPort));

        sb.append("\nNEW_ID=$(content query --uri content://telephony/carriers --projection _id --where \"apn=")
                .append(sqlSingleQuote(apn)).append(" AND numeric=").append(sqlSingleQuote(numeric))
                .append("\" | sed -n 's/.*_id=\\([0-9]*\\).*/\\1/p' | tail -n 1)\n")
                .append("if [ -n \"$NEW_ID\" ]; then\n")
                .append("  content insert --uri content://telephony/carriers/preferapn --bind apn_id:l:$NEW_ID\n")
                .append("  echo PREFERRED_APN_ID=$NEW_ID\n")
                .append("fi\n");

        ShellExecutor.Result res = ShellExecutor.runSu(sb.toString(), 8);
        if (res.isSuccess()) {
            return new OpResult(true, "已添加并切换 APN: " + apn + "\n" + res.stdout.trim());
        }
        return new OpResult(false, "添加 APN 失败: " + res.combined());
    }

    public static OpResult testEpdgDns(String mcc, String mnc) {
        if (mcc.isEmpty() || mnc.isEmpty()) {
            return new OpResult(false, "当前卡缺少 MCC/MNC，无法构造 ePDG 域名");
        }
        String paddedMnc = mnc.length() == 2 ? ("0" + mnc) : (mnc.length() == 1 ? ("00" + mnc) : mnc);
        String host = String.format(Locale.US, "epdg.epc.mnc%s.mcc%s.pub.3gppnetwork.org", paddedMnc, mcc);
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            StringBuilder sb = new StringBuilder();
            sb.append("域名: ").append(host).append("\n解析结果 (").append(addrs.length).append(" 条):\n");
            for (InetAddress addr : addrs) {
                sb.append("  • ").append(addr.getHostAddress()).append("\n");
            }
            return new OpResult(true, sb.toString().trim());
        } catch (Exception e) {
            return new OpResult(false, "域名: " + host + "\nDNS 解析失败: " + e.getMessage());
        }
    }

    public static OpResult fetchImsLogs() {
        String cmd = "logcat -b radio -b main -d | grep -iE 'QImsService|ImsManager|ImsConfig|OPSimDataSettings|wfc|vowifi|iwlan|epdg|imsdatadaemon' | tail -n 60";
        ShellExecutor.Result res = ShellExecutor.runSu(cmd, 8);
        if (!res.stdout.trim().isEmpty()) {
            return new OpResult(true, res.stdout.trim());
        }
        if (res.isSuccess()) {
            return new OpResult(true, "（当前缓冲区没有匹配到 IMS/VoWiFi 相关日志，可切换飞行模式或进入设置后重试）");
        }
        return new OpResult(false, "读取日志失败（需要 Root）:\n" + res.combined());
    }

    public static String formatSnapshotReport(DeviceSnapshot s) {
        StringBuilder sb = new StringBuilder();
        sb.append("设备: ").append(s.deviceModel).append('\n');
        sb.append("Root: ").append(s.rootAvailable ? "可用" : "未授权/不可用")
                .append(" | SELinux: ").append(s.selinuxMode)
                .append(" | 区域: ").append(nonEmpty(s.oemRegion, "未知")).append('\n');
        sb.append("移动数据: ").append(flagText(s.mobileDataEnabled))
                .append(" | 数据漫游: ").append(flagText(s.globalDataRoaming))
                .append(" | 飞行模式: ").append(s.airplaneModeOn == 1 ? "开启" : "关闭").append('\n');
        sb.append("Wi-Fi: ").append(s.wifiSummary)
                .append(" | ePDG IPsec SA: ").append(s.ipsecSaCount).append('\n');
        sb.append("IMS 调试属性: volte_ovr=").append(nonEmpty(s.dbgVolteOvr, "-"))
                .append(" vt_ovr=").append(nonEmpty(s.dbgVtOvr, "-"))
                .append(" wfc_ovr=").append(nonEmpty(s.dbgWfcOvr, "-"))
                .append(" disableADBLogs=").append(nonEmpty(s.imsDisableAdbLogs, "-")).append('\n');
        sb.append("IMS 进程: ").append(s.imsProcesses.isEmpty() ? "未检测到" : String.join(", ", s.imsProcesses)).append('\n');
        for (SimSlotInfo sim : s.sims) {
            sb.append("\n[").append(sim.displayLabel()).append("]\n");
            sb.append("  SIM状态: ").append(nonEmpty(sim.simState, "-"))
                    .append(" | MCCMNC: ").append(nonEmpty(sim.simOperatorNumeric, "-"))
                    .append(" | ICCID: ").append(nonEmpty(sim.iccId, "-")).append('\n');
            sb.append("  驻网: ").append(nonEmpty(sim.networkOperatorName, "-"))
                    .append(" (").append(nonEmpty(sim.networkOperatorNumeric, "-")).append(") ")
                    .append(nonEmpty(sim.networkType, "-"))
                    .append(sim.isRoaming ? " [漫游]" : "").append('\n');
            if (!sim.signalSummary.isEmpty() || !sim.cellSummary.isEmpty()) {
                sb.append("  信号/小区: ").append(sim.signalSummary).append(" ").append(sim.cellSummary).append('\n');
            }
            if (sim.slotIndex >= 0) {
                sb.append("  实时Wi-Fi Calling: ").append(sim.liveVowifiRegistered ? "是" : "否")
                        .append(" | IMS制式: ").append(sim.imsRegTech)
                        .append(sim.liveImsDetail.isEmpty() ? "" : " (" + sim.liveImsDetail + ")").append('\n');
            }
            sb.append("  VoLTE=").append(flagText(sim.volteVtEnabled))
                    .append(" | WFC=").append(flagText(sim.wfcImsEnabled))
                    .append(" (mode=").append(wfcModeText(sim.wfcImsMode)).append(")")
                    .append(" | 漫游WFC=").append(flagText(sim.wfcRoamingEnabled)).append('\n');
            if (!sim.preferApn.isEmpty()) {
                sb.append("  APN: ").append(sim.preferApn.name).append(" / ").append(sim.preferApn.apn)
                        .append(" (").append(sim.preferApn.type).append(")\n");
            }
        }
        return sb.toString();
    }

    // ==================== Helpers & Parsers ====================

    private static OpResult execSuOp(String cmd, String successMsg) {
        ShellExecutor.Result res = ShellExecutor.runSu(cmd, 10);
        if (res.isSuccess()) {
            return new OpResult(true, successMsg);
        }
        return new OpResult(false, "操作失败（需要 Root）: " + res.combined());
    }

    private static int readGlobalInt(Context context, String key, int fallback) {
        try {
            return Settings.Global.getInt(context.getContentResolver(), key, fallback);
        } catch (SecurityException e) {
            return fallback;
        }
    }

    private static String getLocalWifiSummary() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!"wlan0".equals(nif.getName()) || !nif.isUp()) continue;
                List<String> ips = new ArrayList<>();
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                        ips.add(addr.getHostAddress());
                    }
                }
                return ips.isEmpty() ? "wlan0 已启用（无公网/内网IP）" : String.join(", ", ips);
            }
        } catch (Exception ignored) {
        }
        return "未连接";
    }

    private static Map<String, String> splitSections(String text) {
        Map<String, String> map = new LinkedHashMap<>();
        String current = "";
        StringBuilder buf = new StringBuilder();
        for (String line : text.split("\n")) {
            if (line.startsWith("===") && line.endsWith("===")) {
                if (!current.isEmpty()) {
                    map.put(current, buf.toString());
                }
                current = line.substring(3, line.length() - 3).trim();
                buf.setLength(0);
            } else {
                buf.append(line).append('\n');
            }
        }
        if (!current.isEmpty()) {
            map.put(current, buf.toString());
        }
        return map;
    }

    private static void parseSettingsSection(String text, DeviceSnapshot snap) {
        Map<String, String> kv = parseKeyValues(text);
        snap.mobileDataEnabled = parseIntSafe(kv.get("mobile_data"), snap.mobileDataEnabled);
        snap.airplaneModeOn = parseIntSafe(kv.get("airplane_mode_on"), snap.airplaneModeOn);
        snap.globalDataRoaming = parseIntSafe(kv.get("data_roaming"), snap.globalDataRoaming);
    }

    private static Map<String, String> parseKeyValues(String text) {
        Map<String, String> map = new HashMap<>();
        for (String line : text.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                if (!"null".equalsIgnoreCase(v)) {
                    map.put(k, v);
                }
            }
        }
        return map;
    }

    private static Map<String, String> parseProps(String text) {
        Map<String, String> map = new HashMap<>();
        Pattern p = Pattern.compile("^\\[([^\\]]+)\\]: \\[(.*)\\]$");
        for (String line : text.split("\n")) {
            Matcher m = p.matcher(line.trim());
            if (m.matches()) {
                map.put(m.group(1), m.group(2));
            }
        }
        return map;
    }

    private static List<String> parseImsProcesses(String text) {
        List<String> list = new ArrayList<>();
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            String[] parts = trimmed.split("\\s+");
            if (parts.length > 0) {
                String proc = parts[parts.length - 1];
                if (!list.contains(proc)) list.add(proc);
            }
        }
        return list;
    }

    private static List<Map<String, String>> parseContentRows(String text) {
        List<Map<String, String>> rows = new ArrayList<>();
        for (String line : text.split("\n")) {
            if (!line.startsWith("Row:")) continue;
            int firstSpace = line.indexOf(' ', 5);
            if (firstSpace < 0) continue;
            String body = line.substring(firstSpace + 1).trim();
            Map<String, String> map = new HashMap<>();
            String[] parts = body.split(", (?=[a-zA-Z0-9_]+=)");
            for (String part : parts) {
                int eq = part.indexOf('=');
                if (eq > 0) {
                    String k = part.substring(0, eq).trim();
                    String v = part.substring(eq + 1).trim();
                    if (!"NULL".equals(v) && !"null".equals(v)) {
                        map.put(k, v);
                    }
                }
            }
            rows.add(map);
        }
        return rows;
    }

    private static ApnInfo parsePreferApn(String text) {
        ApnInfo apn = new ApnInfo();
        List<Map<String, String>> rows = parseContentRows(text);
        if (!rows.isEmpty()) {
            Map<String, String> r = rows.get(0);
            apn.id = r.getOrDefault("_id", "");
            apn.name = r.getOrDefault("name", "");
            apn.apn = r.getOrDefault("apn", "");
            apn.numeric = r.getOrDefault("numeric", "");
            apn.type = r.getOrDefault("type", "");
            apn.protocol = r.getOrDefault("protocol", "");
            apn.roamingProtocol = r.getOrDefault("roaming_protocol", "");
            apn.proxy = r.getOrDefault("proxy", "");
            apn.port = r.getOrDefault("port", "");
        }
        return apn;
    }

    private static Map<Integer, String[]> parseRegistry(String text) {
        Map<Integer, String[]> result = new HashMap<>();
        int currentPhone = -1;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("Phone Id=")) {
                currentPhone = parseIntSafe(line.substring("Phone Id=".length()), -1);
                if (currentPhone >= 0 && !result.containsKey(currentPhone)) {
                    result.put(currentPhone, new String[]{"", "", "", "", ""});
                }
                continue;
            }
            if (currentPhone < 0) continue;
            String[] slot = result.get(currentPhone);
            if (line.startsWith("mServiceState=")) {
                slot[0] = extractRegex(line, "mVoiceRegState=([0-9]+\\([^)]+\\))");
                slot[1] = extractRegex(line, "mDataRegState=([0-9]+\\([^)]+\\))");
                String earfcn = extractRegex(line, "mEarfcn=([0-9-]+)");
                String pci = extractRegex(line, "mPci=([0-9-]+)");
                String tac = extractRegex(line, "mTac=([0-9-]+)");
                List<String> cellParts = new ArrayList<>();
                if (!earfcn.isEmpty() && !"-1".equals(earfcn)) cellParts.add("EARFCN " + earfcn);
                if (!pci.isEmpty() && !"-1".equals(pci)) cellParts.add("PCI " + pci);
                if (!tac.isEmpty() && !"-1".equals(tac)) cellParts.add("TAC " + tac);
                slot[3] = String.join(" | ", cellParts);
                boolean wlanReg = (line.contains("transportType=WLAN")
                        && (line.contains("registrationState=HOME") || line.contains("registrationState=ROAMING")))
                        || line.contains("accessNetworkTechnology=IWLAN")
                        || line.contains("(IWLAN)")
                        || line.contains("mIsIwlanPreferred=true");
                if (wlanReg) {
                    slot[4] = "IWLAN";
                }
            } else if (line.startsWith("mSignalStrength=")) {
                String rsrp = extractRegex(line, "rsrp=([0-9-]+)");
                String rsrq = extractRegex(line, "rsrq=([0-9-]+)");
                String rssnr = extractRegex(line, "rssnr=([0-9-]+)");
                String level = extractRegex(line, "level=([0-9]+)");
                List<String> sigParts = new ArrayList<>();
                if (!rsrp.isEmpty() && !rsrp.contains("2147483647")) sigParts.add("RSRP " + rsrp + " dBm");
                if (!rsrq.isEmpty() && !rsrq.contains("2147483647")) sigParts.add("RSRQ " + rsrq);
                if (!rssnr.isEmpty() && !rssnr.contains("2147483647")) sigParts.add("SNR " + rssnr);
                if (!level.isEmpty()) sigParts.add("格数 " + level + "/4");
                slot[2] = String.join(" | ", sigParts);
            }
        }
        return result;
    }

    private static Map<Integer, Map<String, String>> parsePhoneIms(String text) {
        Map<Integer, Map<String, String>> bySlot = new HashMap<>();
        int currentSlot = 0;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            String id = extractRegex(line, "(?:Phone Id|mPhoneId)=([0-9]+)");
            if (!id.isEmpty()) {
                currentSlot = parseIntSafe(id, currentSlot);
            }
            Map<String, String> m = bySlot.computeIfAbsent(currentSlot, k -> new HashMap<>());
            for (String key : new String[]{"isImsRegistered", "isVolteEnabled", "isWifiCallingEnabled", "mImsRegistrationTech", "isWfcEnabled"}) {
                String v = extractRegex(line, key + "\\s*=\\s*([a-zA-Z0-9_()]+)");
                if (!v.isEmpty()) m.put(key, v);
            }
        }
        return bySlot;
    }

    private static Map<Integer, Map<String, String>> parseRadioWfc(String text) {
        Map<Integer, Map<String, String>> bySlot = new HashMap<>();
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            String slotStr = extractRegex(line, "(?:ImsPhoneCallTracker:\\s*\\[|GsmSST-)([0-9]+)");
            int slot = parseIntSafe(slotStr, -1);
            if (slot < 0) continue;
            Map<String, String> m = bySlot.computeIfAbsent(slot, k -> new HashMap<>());
            String volte = extractRegex(line, "VoLTE\\s*=\\s*(true|false)");
            if (!volte.isEmpty()) m.put("volte", volte);
            String vowifi = extractRegex(line, "VoWifi\\s*=\\s*(true|false)");
            if (!vowifi.isEmpty()) m.put("vowifi", vowifi);
            String capVolte = extractRegex(line, "isVolteEnabled=(true|false)");
            if (!capVolte.isEmpty()) m.put("volte", capVolte);
            String capVowifi = extractRegex(line, "isVowifiEnabled=(true|false)");
            if (!capVowifi.isEmpty()) m.put("vowifi", capVowifi);
            String sstWfc = extractRegex(line, "isWifiCallingEnabled\\s*=\\s*(true|false)");
            if (!sstWfc.isEmpty()) m.put("sstWfc", sstWfc);
        }
        return bySlot;
    }

    private static void applyLiveImsState(SimSlotInfo s, String regIwlan,
                                          Map<String, String> phoneIms,
                                          Map<String, String> radioWfc,
                                          int ipsecSaCount) {
        boolean loaded = "LOADED".equalsIgnoreCase(s.simState) || "READY".equalsIgnoreCase(s.simState);
        if (!loaded) {
            s.imsRegTech = "未插卡";
            return;
        }
        boolean volte = false;
        boolean vowifi = false;
        List<String> details = new ArrayList<>();

        if ("IWLAN".equals(regIwlan)) {
            vowifi = true;
            details.add("ServiceState=IWLAN");
        }
        if (phoneIms != null) {
            if ("true".equalsIgnoreCase(phoneIms.get("isVolteEnabled"))) volte = true;
            if ("true".equalsIgnoreCase(phoneIms.get("isWifiCallingEnabled"))
                    || "true".equalsIgnoreCase(phoneIms.get("isWfcEnabled"))) vowifi = true;
            String tech = phoneIms.getOrDefault("mImsRegistrationTech", "");
            if (tech.contains("IWLAN") || "1".equals(tech)) vowifi = true;
            else if (tech.contains("LTE") || "0".equals(tech)) volte = true;
        }
        if (radioWfc != null) {
            if ("true".equalsIgnoreCase(radioWfc.get("volte"))) volte = true;
            if ("true".equalsIgnoreCase(radioWfc.get("vowifi"))) vowifi = true;
            if (radioWfc.containsKey("volte") || radioWfc.containsKey("vowifi")) {
                details.add("VoLTE=" + radioWfc.getOrDefault("volte", "-")
                        + ", VoWifi=" + radioWfc.getOrDefault("vowifi", "-"));
            }
            if (radioWfc.containsKey("sstWfc")) {
                details.add("SST.Wfc=" + radioWfc.get("sstWfc"));
            }
        }
        if (ipsecSaCount > 0 && details.stream().noneMatch(d -> d.contains("SA="))) {
            details.add("IPsec SA=" + ipsecSaCount);
        }

        s.liveVolteRegistered = volte;
        s.liveVowifiRegistered = vowifi;
        if (vowifi) {
            s.imsRegTech = "IWLAN (Wi-Fi Calling)";
        } else if (volte) {
            s.imsRegTech = "LTE (VoLTE)";
        } else {
            s.imsRegTech = "未注册 IMS";
        }
        s.liveImsDetail = String.join(" | ", details);
    }

    private static Map<Integer, Map<String, String>> parseCarrierConfig(String text) {
        Map<Integer, Map<String, String>> bySub = new HashMap<>();
        int currentSub = -1;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.contains("CarrierConfig for subId") || line.contains("subId=")) {
                String subStr = extractRegex(line, "subId[= ]+([0-9]+)");
                if (!subStr.isEmpty()) {
                    currentSub = parseIntSafe(subStr, -1);
                    if (currentSub >= 0) {
                        bySub.computeIfAbsent(currentSub, k -> new HashMap<>());
                    }
                }
            } else if (currentSub >= 0 && line.contains("=")) {
                int eq = line.indexOf('=');
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                bySub.get(currentSub).put(k, v);
            }
        }
        return bySub;
    }

    private static String extractRegex(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        return m.find() ? m.group(1) : "";
    }

    private static String[] splitCsv(String val, int size) {
        String[] out = new String[size];
        for (int i = 0; i < size; i++) out[i] = "";
        if (val == null || val.isEmpty()) return out;
        String[] raw = val.split(",", -1);
        for (int i = 0; i < Math.min(size, raw.length); i++) {
            out[i] = raw[i].trim();
        }
        return out;
    }

    private static int parseIntSafe(String s, int fallback) {
        if (s == null || s.isEmpty() || "null".equalsIgnoreCase(s)) return fallback;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String shQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String sqlSingleQuote(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    public static String nonEmpty(String s, String fallback) {
        return (s == null || s.trim().isEmpty()) ? fallback : s.trim();
    }

    public static String flagText(int val) {
        if (val == 1) return "已开启 (1)";
        if (val == 0) return "已关闭 (0)";
        return "未设置 (-1)";
    }

    public static String wfcModeText(int mode) {
        if (mode == 0) return "仅 Wi-Fi (0)";
        if (mode == 1) return "蜂窝优先 (1)";
        if (mode == 2) return "Wi-Fi 优先 (2)";
        return "未设置 (" + mode + ")";
    }
}
