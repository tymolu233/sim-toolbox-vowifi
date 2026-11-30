package com.simtool.manager.vowifi;

import android.os.IBinder;

import java.lang.reflect.Method;
import java.util.Arrays;

/**
 * Standalone privileged CLI entrypoint launched via:
 *   su 1001 -c "CLASSPATH=<apk> app_process /system/bin com.simtool.manager.vowifi.SimAuthBridge <cmd> ..."
 * Running as UID 1001 (radio / com.android.phone) lets us call IPhoneSubInfo and
 * ITelephony.getIccAuthentication directly against the local SIM slot without OMAPI.
 */
public final class SimAuthBridge {

    private static final String CALLING_PKG = "com.android.phone";
    private static final int APPTYPE_USIM = 2;
    private static final int APPTYPE_ISIM = 5;
    private static final int AUTHTYPE_EAP_AKA = 129;

    public static void main(String[] args) {
        if (args == null || args.length < 2) {
            System.out.println("ERR:usage: SimAuthBridge <imsi|isim|auth> <subId> [b64Challenge] [appType]");
            System.exit(2);
            return;
        }
        String cmd = args[0];
        int subId;
        try {
            subId = Integer.parseInt(args[1]);
        } catch (NumberFormatException e) {
            System.out.println("ERR:invalid subId: " + args[1]);
            System.exit(2);
            return;
        }

        try {
            if ("imsi".equals(cmd)) {
                String imsi = readImsi(subId);
                if (imsi == null || imsi.trim().isEmpty()) {
                    System.out.println("ERR:empty IMSI for subId=" + subId);
                    System.exit(1);
                } else {
                    System.out.println("OK:" + imsi.trim());
                }
            } else if ("isim".equals(cmd)) {
                System.out.println("OK:" + readIsimAndSmsc(subId));
            } else if ("auth".equals(cmd)) {
                if (args.length < 3) {
                    System.out.println("ERR:missing base64 challenge");
                    System.exit(2);
                    return;
                }
                int appType = APPTYPE_USIM;
                if (args.length >= 4) {
                    appType = Integer.parseInt(args[3]);
                }
                String resp = callIccAuthentication(subId, args[2], appType);
                if (resp == null || resp.trim().isEmpty()) {
                    System.out.println("ERR:null or empty SIM auth response for subId=" + subId + " appType=" + appType);
                    System.exit(1);
                } else {
                    System.out.println("OK:" + resp.trim());
                }
            } else {
                System.out.println("ERR:unknown command: " + cmd);
                System.exit(2);
            }
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            System.out.println("ERR:" + cause.getClass().getSimpleName() + ": " + cause.getMessage());
            System.exit(1);
        }
    }

    private static Object getServiceProxy(String serviceName, String stubClassName) throws Exception {
        Class<?> smClass = Class.forName("android.os.ServiceManager");
        Method getService = smClass.getMethod("getService", String.class);
        IBinder binder = (IBinder) getService.invoke(null, serviceName);
        if (binder == null) {
            throw new IllegalStateException("ServiceManager returned null for " + serviceName);
        }
        Class<?> stubClass = Class.forName(stubClassName);
        Method asInterface = stubClass.getMethod("asInterface", IBinder.class);
        return asInterface.invoke(null, binder);
    }

    private static String readImsi(int subId) throws Exception {
        Object subInfo = getServiceProxy("iphonesubinfo", "com.android.internal.telephony.IPhoneSubInfo$Stub");
        Method[] methods = subInfo.getClass().getMethods();
        Method m3 = findMethod(methods, "getSubscriberIdForSubscriber", int.class, String.class, String.class);
        if (m3 != null) {
            return (String) m3.invoke(subInfo, subId, CALLING_PKG, null);
        }
        Method m2 = findMethod(methods, "getSubscriberIdForSubscriber", int.class, String.class);
        if (m2 != null) {
            return (String) m2.invoke(subInfo, subId, CALLING_PKG);
        }
        Method m1 = findMethod(methods, "getSubscriberId", String.class);
        if (m1 != null) {
            return (String) m1.invoke(subInfo, CALLING_PKG);
        }
        throw new NoSuchMethodException("No matching getSubscriberId method on IPhoneSubInfo");
    }

    private static String readIsimAndSmsc(int subId) {
        String impi = "";
        String domain = "";
        String impu = "";
        String smsc = "";
        try {
            Object subInfo = getServiceProxy("iphonesubinfo", "com.android.internal.telephony.IPhoneSubInfo$Stub");
            impi = sanitizeField(invokeSubInfoString(subInfo, "getIsimImpi", subId));
            domain = sanitizeField(invokeSubInfoString(subInfo, "getIsimDomain", subId));
            impu = sanitizeField(invokeSubInfoStringArrayFirst(subInfo, "getIsimImpu", subId));
        } catch (Throwable ignored) {
        }
        try {
            Object isms = getServiceProxy("isms", "com.android.internal.telephony.ISms$Stub");
            smsc = sanitizeField(invokeSmscQuery(isms, subId));
        } catch (Throwable ignored) {
        }
        return "impi=" + impi + "|domain=" + domain + "|impu=" + impu + "|smsc=" + smsc;
    }

    private static String invokeSubInfoString(Object subInfo, String methodName, int subId) {
        try {
            Method[] methods = subInfo.getClass().getMethods();
            Method m3 = findMethod(methods, methodName, int.class, String.class, String.class);
            if (m3 != null) return (String) m3.invoke(subInfo, subId, CALLING_PKG, null);
            Method m2 = findMethod(methods, methodName, int.class, String.class);
            if (m2 != null) return (String) m2.invoke(subInfo, subId, CALLING_PKG);
            Method m1 = findMethod(methods, methodName, int.class);
            if (m1 != null) return (String) m1.invoke(subInfo, subId);
            Method m0 = findMethod(methods, methodName);
            if (m0 != null) return (String) m0.invoke(subInfo);
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String invokeSubInfoStringArrayFirst(Object subInfo, String methodName, int subId) {
        try {
            Method[] methods = subInfo.getClass().getMethods();
            String[] arr = null;
            Method m3 = findMethod(methods, methodName, int.class, String.class, String.class);
            if (m3 != null) arr = (String[]) m3.invoke(subInfo, subId, CALLING_PKG, null);
            else {
                Method m2 = findMethod(methods, methodName, int.class, String.class);
                if (m2 != null) arr = (String[]) m2.invoke(subInfo, subId, CALLING_PKG);
                else {
                    Method m1 = findMethod(methods, methodName, int.class);
                    if (m1 != null) arr = (String[]) m1.invoke(subInfo, subId);
                    else {
                        Method m0 = findMethod(methods, methodName);
                        if (m0 != null) arr = (String[]) m0.invoke(subInfo);
                    }
                }
            }
            if (arr != null) {
                for (String s : arr) {
                    if (s != null && !s.trim().isEmpty()) return s.trim();
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String invokeSmscQuery(Object isms, int subId) {
        try {
            Method[] methods = isms.getClass().getMethods();
            Method m3 = findMethod(methods, "getSmscAddressFromIccEfForSubscriber", int.class, String.class, String.class);
            if (m3 != null) return (String) m3.invoke(isms, subId, CALLING_PKG, null);
            Method m2 = findMethod(methods, "getSmscAddressFromIccEfForSubscriber", int.class, String.class);
            if (m2 != null) return (String) m2.invoke(isms, subId, CALLING_PKG);
            Method m1 = findMethod(methods, "getSmscAddressFromIccEfForSubscriber", int.class);
            if (m1 != null) return (String) m1.invoke(isms, subId);
            Method mLegacy = findMethod(methods, "getSmscAddressFromIccEf", String.class);
            if (mLegacy != null) return (String) mLegacy.invoke(isms, CALLING_PKG);
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String sanitizeField(String value) {
        if (value == null) return "";
        return value.replace("|", "").replace("\r", "").replace("\n", "").trim();
    }

    private static String callIccAuthentication(int subId, String b64Challenge, int appType) throws Exception {
        Object subInfo = getServiceProxy("iphonesubinfo", "com.android.internal.telephony.IPhoneSubInfo$Stub");
        String resp = invokeIccAuthMethod(subInfo, "getIccSimChallengeResponse", subId, b64Challenge, appType);
        if (!NO_MATCH.equals(resp)) {
            return resp;
        }
        Object telephony = getServiceProxy("phone", "com.android.internal.telephony.ITelephony$Stub");
        resp = invokeIccAuthMethod(telephony, "getIccAuthentication", subId, b64Challenge, appType);
        if (!NO_MATCH.equals(resp)) {
            return resp;
        }
        throw new NoSuchMethodException("No supported SIM auth method; IPhoneSubInfo="
                + describeOverloads(subInfo.getClass(), "getIccSimChallengeResponse")
                + " ITelephony=" + describeOverloads(telephony.getClass(), "getIccAuthentication"));
    }

    private static final String NO_MATCH = "__SIM_BRIDGE_NO_MATCH__";

    private static String invokeIccAuthMethod(Object target, String methodName,
                                              int subId, String b64Challenge, int appType) throws Exception {
        for (Method m : target.getClass().getMethods()) {
            if (!methodName.equals(m.getName())) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 4 && pt[0] == int.class && pt[1] == int.class
                    && pt[2] == int.class && pt[3] == String.class) {
                return (String) m.invoke(target, subId, appType, AUTHTYPE_EAP_AKA, b64Challenge);
            }
            if (pt.length == 5 && pt[0] == int.class && pt[1] == String.class
                    && pt[2] == int.class && pt[3] == int.class && pt[4] == String.class) {
                return (String) m.invoke(target, subId, CALLING_PKG, appType, AUTHTYPE_EAP_AKA, b64Challenge);
            }
            if (pt.length == 5 && pt[0] == int.class && pt[1] == int.class
                    && pt[2] == int.class && pt[3] == String.class && pt[4] == String.class) {
                return (String) m.invoke(target, subId, appType, AUTHTYPE_EAP_AKA, b64Challenge, CALLING_PKG);
            }
            if (pt.length == 6 && pt[0] == int.class && pt[1] == String.class && pt[2] == String.class
                    && pt[3] == int.class && pt[4] == int.class && pt[5] == String.class) {
                return (String) m.invoke(target, subId, CALLING_PKG, null, appType, AUTHTYPE_EAP_AKA, b64Challenge);
            }
        }
        return NO_MATCH;
    }

    private static Method findMethod(Method[] methods, String name, Class<?>... params) {
        for (Method m : methods) {
            if (m.getName().equals(name) && Arrays.equals(m.getParameterTypes(), params)) {
                return m;
            }
        }
        return null;
    }

    private static String describeOverloads(Class<?> cls, String name) {
        StringBuilder sb = new StringBuilder();
        for (Method m : cls.getMethods()) {
            if (m.getName().equals(name)) {
                sb.append(Arrays.toString(m.getParameterTypes())).append("; ");
            }
        }
        return sb.toString();
    }
}
