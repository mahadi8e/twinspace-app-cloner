package top.niunaijun.blackbox.app.dispatcher;

import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Process;

import java.util.HashMap;
import java.util.Map;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.entity.ServiceRecord;
import top.niunaijun.blackbox.entity.UnbindRecord;
import top.niunaijun.blackbox.proxy.record.ProxyServiceRecord;

import static android.app.Service.START_NOT_STICKY;



public class AppServiceDispatcher {
    public static final String TAG = "AppServiceDispatcher";

    private static final AppServiceDispatcher sServiceDispatcher = new AppServiceDispatcher();

    private Map<Intent.FilterComparison, ServiceRecord> mService = new HashMap<>();

    public static AppServiceDispatcher get() {
        return sServiceDispatcher;
    }

    private final Handler mHandler = BlackBoxCore.get().getHandler();

    public IBinder onBind(Intent proxyIntent) {
        ProxyServiceRecord serviceRecord = ProxyServiceRecord.create(proxyIntent);
        Intent intent = serviceRecord.mServiceIntent;
        ServiceInfo serviceInfo = serviceRecord.mServiceInfo;

        if (intent == null || serviceInfo == null) {
            android.util.Log.e("TS_BOOT", "AppServiceDispatcher.onBind NULL record intent=" + intent + " serviceInfo=" + serviceInfo);
            return null;
        }

        // TwinSpace, 2026-11-28 (TS_BOOT): trace the authenticator
        // bind -- if this returns null, onServiceConnected never fires
        // and Google sign-in just retries forever.
        android.util.Log.e("TS_BOOT", "AppServiceDispatcher.onBind service=" + serviceInfo.name + " pkg=" + serviceInfo.packageName);

        // TwinSpace, 2026-11-29 (TS_BOOT): verify Binder.getCallingUid()
        // inside this guest process returns what getCallingBUid()
        // returns, while the authenticator runs. Diagnostic only.
        // onBind runs on the guest's main thread; getCallingUid()
        // there goes through the BinderHook, so it exercises the
        // same remap the authenticator would see.
        if ("com.google.android.gms".equals(serviceInfo.packageName)
                && serviceInfo.name != null
                && serviceInfo.name.contains("GoogleAccountAuthenticatorService")) {
            try {
                int hookedUid = Binder.getCallingUid();
                int buid = BlackBoxCore.getCallingBUid();
                int myUid = Process.myUid();
                android.util.Log.e("TS_BOOT", "CallingUidCheck service=" + serviceInfo.name
                        + " Binder.getCallingUid()=" + hookedUid
                        + " getCallingBUid()=" + buid
                        + " Process.myUid()=" + myUid
                        + " match=" + (hookedUid == buid));
            } catch (Throwable t) {
                android.util.Log.e("TS_BOOT", "CallingUidCheck FAILED " + t);
            }
        }

        Service service = getOrCreateService(serviceRecord);
        if (service == null) {
            android.util.Log.e("TS_BOOT", "AppServiceDispatcher.onBind getOrCreateService NULL service=" + serviceInfo.name);
            return null;
        }

        // TwinSpace, 2026-11-30 (TS_ACCT): probe how PermissionEnforcer
        // checks ACCOUNT_MANAGER on this device. Diagnostic only -- runs
        // once per process, for the GMS authenticator service only.
        if ("com.google.android.gms".equals(serviceInfo.packageName)
                && serviceInfo.name != null
                && serviceInfo.name.contains("GoogleAccountAuthenticatorService")) {
            logPermissionEnforcerProbe(service);
        }

        intent.setExtrasClassLoader(service.getClassLoader());

        ServiceRecord record = findRecord(intent);
        record.incrementAndGetBindCount(intent);
        if (record.hasBinder(intent)) {
            if (record.isRebind()) {
                service.onRebind(intent);
                record.setRebind(false);
            }
            // TwinSpace, 2026-11-29 (TS_BOOT): this early return
            // used to be silent, so a rebind looked like onBind
            // never returned. Log it.
            android.util.Log.e("TS_BOOT", "AppServiceDispatcher.onBind onBind returned cached binder service=" + serviceInfo.name);
            return record.getBinder(intent);
        }

        // TwinSpace, 2026-12-01 (TS_ACCT): patch the SERVICE context's
        // enforcer (and the system context's) BEFORE service.onBind
        // creates the Stub. The enforcer is per-Context (PermProbe
        // 2026-12-01: sameAsAppContext=false), so the app context's
        // enforcer patched at init is a different instance from the
        // one the Stub uses. Patching here targets the exact instance
        // the Stub will be created with. GMS authenticator only.
        if ("com.google.android.gms".equals(serviceInfo.packageName)
                && serviceInfo.name != null
                && serviceInfo.name.contains("GoogleAccountAuthenticatorService")) {
            top.niunaijun.blackbox.fake.service.PermissionEnforcerFix.patchContextEnforcer(service, "service");
            top.niunaijun.blackbox.fake.service.PermissionEnforcerFix.patchSystemEnforcer();
        }

        try {
            IBinder iBinder = service.onBind(intent);
            android.util.Log.e("TS_BOOT", "AppServiceDispatcher.onBind onBind returned " + (iBinder == null ? "NULL" : "binder") + " service=" + serviceInfo.name);
            record.addBinder(intent, iBinder);
            // TwinSpace, 2026-12-01 (TS_ACCT): if the guest-init
            // PermFix did not verify (or the Stub holds a different
            // enforcer), try the fallbacks in order: (a) patch the
            // Stub's own enforcer field, (b) replace the
            // permission_enforcer fetcher. GMS authenticator only.
            if (iBinder != null
                    && "com.google.android.gms".equals(serviceInfo.packageName)
                    && serviceInfo.name != null
                    && serviceInfo.name.contains("GoogleAccountAuthenticatorService")) {
                top.niunaijun.blackbox.fake.service.PermissionEnforcerFix.tryFallbacks(iBinder, service);
            }
            return iBinder;
        } catch (Throwable e) {
            android.util.Log.e("TS_BOOT", "AppServiceDispatcher.onBind onBind THREW service=" + serviceInfo.name, e);
            e.printStackTrace();
        }
        return null;
    }

    // TwinSpace, 2026-11-30 (TS_ACCT): runtime probe of how
    // PermissionEnforcer checks ACCOUNT_MANAGER on this device.
    // Diagnostic only -- no behaviour change. Runs once per process,
    // for the GMS authenticator service only. All @hide APIs are reached
    // by reflection so nothing here needs a compile-time hidden reference.
    private static final String TS_ACCT = "TS_ACCT";
    private static boolean sPermProbeLogged = false;

    private static void logPermissionEnforcerProbe(Service service) {
        if (sPermProbeLogged) {
            return;
        }
        sPermProbeLogged = true;
        try {
            android.content.Context ctx = service;
            // 1. The PermissionEnforcer instance (fromContext): its class
            //    and its fields.
            try {
                Class<?> enforcerClass = Class.forName("android.os.PermissionEnforcer");
                java.lang.reflect.Method fromContext = enforcerClass.getMethod("fromContext", android.content.Context.class);
                Object enforcer = fromContext.invoke(null, ctx);
                if (enforcer == null) {
                    android.util.Log.d(TS_ACCT, "PermProbe enforcer=null");
                } else {
                    StringBuilder fields = new StringBuilder();
                    Class<?> c = enforcer.getClass();
                    while (c != null && c != Object.class) {
                        for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                            if (fields.length() > 0) fields.append(",");
                            fields.append(f.getName()).append(":").append(f.getType().getSimpleName());
                        }
                        c = c.getSuperclass();
                    }
                    android.util.Log.d(TS_ACCT, "PermProbe enforcer class=" + enforcer.getClass().getName() + " fields=[" + fields + "]");
                }
            } catch (Throwable t) {
                android.util.Log.d(TS_ACCT, "PermProbe enforcer FAILED " + t);
            }
            // 2. The permission_checker binder service.
            try {
                android.os.IBinder b = android.os.ServiceManager.getService("permission_checker");
                String desc = null;
                try {
                    if (b != null) desc = b.getInterfaceDescriptor();
                } catch (Throwable ignored) {
                }
                android.util.Log.d(TS_ACCT, "PermProbe permission_checker binder=" + (b == null ? "null" : b.getClass().getName()) + " descriptor=" + desc);
            } catch (Throwable t) {
                android.util.Log.d(TS_ACCT, "PermProbe permission_checker FAILED " + t);
            }
            // 3. Does ACCOUNT_MANAGER have an app op? (OP_NONE = -1.)
            try {
                java.lang.reflect.Method m = android.app.AppOpsManager.class.getMethod("permissionToOpCode", String.class);
                Object op = m.invoke(null, "android.permission.ACCOUNT_MANAGER");
                android.util.Log.d(TS_ACCT, "PermProbe permissionToOpCode(ACCOUNT_MANAGER)=" + op + " (OP_NONE=-1)");
            } catch (Throwable t) {
                android.util.Log.d(TS_ACCT, "PermProbe permissionToOpCode FAILED " + t);
            }
            // 4. The Context.checkPermission path (IActivityManager, which
            //    IActivityManagerProxy already auto-grants for ACCOUNT_MANAGER).
            try {
                int r = ctx.checkPermission("android.permission.ACCOUNT_MANAGER", Process.myPid(), Process.myUid());
                android.util.Log.d(TS_ACCT, "PermProbe context.checkPermission(ACCOUNT_MANAGER)=" + r + " (0=GRANTED)");
            } catch (Throwable t) {
                android.util.Log.d(TS_ACCT, "PermProbe context.checkPermission FAILED " + t);
            }
            // 5. The PermissionChecker path (IPermissionChecker service) --
            //    the same checkPermissionForDataDelivery the enforcer uses.
            //    If the proxy is installed this returns 0 (granted); if not,
            //    it shows what the real service answers.
            try {
                Class<?> pcClass = Class.forName("android.content.PermissionChecker");
                Class<?> srcClass = Class.forName("android.content.AttributionSource");
                java.lang.reflect.Method m = pcClass.getMethod("checkPermissionForDataDelivery",
                        android.content.Context.class, String.class, int.class, srcClass, String.class);
                Object src = ctx.getAttributionSource();
                Object r = m.invoke(null, ctx, "android.permission.ACCOUNT_MANAGER", Process.myPid(), src, "");
                android.util.Log.d(TS_ACCT, "PermProbe PermissionChecker.checkPermissionForDataDelivery(ACCOUNT_MANAGER)=" + r + " (0=GRANTED)");
            } catch (Throwable t) {
                android.util.Log.d(TS_ACCT, "PermProbe checkPermissionForDataDelivery FAILED " + t);
            }
            // 6. ServiceManager.sCache state -- validates the hook install.
            try {
                java.lang.reflect.Field f = android.os.ServiceManager.class.getDeclaredField("sCache");
                f.setAccessible(true);
                Object cache = f.get(null);
                Object entry = null;
                if (cache instanceof java.util.Map) {
                    entry = ((java.util.Map<?, ?>) cache).get("permission_checker");
                }
                android.util.Log.d(TS_ACCT, "PermProbe sCache has permission_checker=" + (entry != null) + " entryClass=" + (entry == null ? "null" : entry.getClass().getName()));
            } catch (Throwable t) {
                android.util.Log.d(TS_ACCT, "PermProbe sCache FAILED " + t);
            }
            // 7. (2026-12-01) Every declared method of PermissionEnforcer
            //    (name + param types + modifiers) -- shows which
            //    enforce/check overloads exist on this device.
            try {
                Class<?> enforcerClass = Class.forName("android.os.PermissionEnforcer");
                StringBuilder sb = new StringBuilder();
                for (java.lang.reflect.Method m : enforcerClass.getDeclaredMethods()) {
                    if (sb.length() > 0) sb.append(" | ");
                    sb.append(java.lang.reflect.Modifier.toString(m.getModifiers()))
                            .append(" ").append(m.getReturnType().getSimpleName())
                            .append(" ").append(m.getName()).append("(");
                    Class<?>[] ps = m.getParameterTypes();
                    for (int i = 0; i < ps.length; i++) {
                        if (i > 0) sb.append(",");
                        sb.append(ps[i].getSimpleName());
                    }
                    sb.append(")");
                }
                android.util.Log.d(TS_ACCT, "PermProbe enforcer methods=[" + sb + "]");
            } catch (Throwable t) {
                android.util.Log.d(TS_ACCT, "PermProbe enforcer methods FAILED " + t);
            }
            // 8. (2026-12-01) Which constructor fromContext() uses:
            //    all declared constructors of PermissionEnforcer, plus
            //    whether fromContext returns the same instance as
            //    getSystemService (i.e. the cached service instance).
            try {
                Class<?> enforcerClass = Class.forName("android.os.PermissionEnforcer");
                StringBuilder sb = new StringBuilder();
                for (java.lang.reflect.Constructor<?> ctor : enforcerClass.getDeclaredConstructors()) {
                    if (sb.length() > 0) sb.append(" | ");
                    sb.append(java.lang.reflect.Modifier.toString(ctor.getModifiers())).append(" (");
                    Class<?>[] ps = ctor.getParameterTypes();
                    for (int i = 0; i < ps.length; i++) {
                        if (i > 0) sb.append(",");
                        sb.append(ps[i].getSimpleName());
                    }
                    sb.append(")");
                }
                java.lang.reflect.Method fromContext = enforcerClass.getMethod("fromContext", android.content.Context.class);
                Object viaFromContext = fromContext.invoke(null, ctx);
                Object viaGetService = ctx.getSystemService("permission_enforcer");
                android.util.Log.d(TS_ACCT, "PermProbe enforcer constructors=[" + sb + "] fromContext==getSystemService=" + (viaFromContext == viaGetService));
            } catch (Throwable t) {
                android.util.Log.d(TS_ACCT, "PermProbe enforcer constructors FAILED " + t);
            }
            // 9. (2026-12-01) Is the enforcer instance cached? Same
            //    identity on two getSystemService calls on this context,
            //    and on the application context?
            try {
                Object e1 = ctx.getSystemService("permission_enforcer");
                Object e2 = ctx.getSystemService("permission_enforcer");
                Object eApp = ctx.getApplicationContext().getSystemService("permission_enforcer");
                android.util.Log.d(TS_ACCT, "PermProbe enforcer cached sameInstance=" + (e1 == e2)
                        + " sameAsAppContext=" + (e1 == eApp)
                        + " class=" + (e1 == null ? "null" : e1.getClass().getName()));
            } catch (Throwable t) {
                android.util.Log.d(TS_ACCT, "PermProbe enforcer cached FAILED " + t);
            }
        } catch (Throwable t) {
            android.util.Log.d(TS_ACCT, "PermProbe FAILED " + t);
        }
    }

    public int onStartCommand(Intent proxyIntent, int flags, int startId) {
        ProxyServiceRecord stubRecord = ProxyServiceRecord.create(proxyIntent);
        if (stubRecord.mServiceIntent == null || stubRecord.mServiceInfo == null) {
            return START_NOT_STICKY;
        }


        Service service = getOrCreateService(stubRecord);
        if (service == null)
            return START_NOT_STICKY;
        stubRecord.mServiceIntent.setExtrasClassLoader(service.getClassLoader());
        ServiceRecord record = findRecord(stubRecord.mServiceIntent);
        record.setStartId(stubRecord.mStartId);
        try {
            int i = service.onStartCommand(stubRecord.mServiceIntent, flags, stubRecord.mStartId);
            BlackBoxCore.getBActivityManager().onStartCommand(proxyIntent, stubRecord.mUserId);
            return i;
        } catch (Throwable e) {
            e.printStackTrace();
        }
        return START_NOT_STICKY;
    }

    public void onDestroy() {
        if (mService.size() > 0) {
            for (ServiceRecord record : mService.values()) {
                try {
                    record.getService().onDestroy();
                } catch (Throwable e) {
                    e.printStackTrace();
                }
            }
        }
        mService.clear();

    }

    public void onConfigurationChanged(Configuration newConfig) {
        if (mService.size() > 0) {
            for (ServiceRecord record : mService.values()) {
                try {
                    record.getService().onConfigurationChanged(newConfig);
                } catch (Throwable e) {
                    e.printStackTrace();
                }
            }
        }

    }

    public void onLowMemory() {
        if (mService.size() > 0) {
            for (ServiceRecord record : mService.values()) {
                try {
                    record.getService().onLowMemory();
                } catch (Throwable e) {
                    e.printStackTrace();
                }
            }
        }

    }

    public void onTrimMemory(int level) {
        if (mService.size() > 0) {
            for (ServiceRecord record : mService.values()) {
                try {
                    record.getService().onTrimMemory(level);
                } catch (Throwable e) {
                    e.printStackTrace();
                }
            }
        }
        
    }

    public boolean onUnbind(Intent proxyIntent) {
        ProxyServiceRecord stubRecord = ProxyServiceRecord.create(proxyIntent);
        if (stubRecord.mServiceIntent == null || stubRecord.mServiceInfo == null) {
            return false;
        }
        Intent intent = stubRecord.mServiceIntent;

        try {
            UnbindRecord unbindRecord = BlackBoxCore.getBActivityManager().onServiceUnbind(proxyIntent, BlackBoxCore.getUserId());
            if (unbindRecord == null)
                return false;

            Service service = getOrCreateService(stubRecord);
            if (service == null)
                return false;

            stubRecord.mServiceIntent.setExtrasClassLoader(service.getClassLoader());

            ServiceRecord record = findRecord(intent);

            boolean destroy = unbindRecord.getStartId() == 0;
            if (destroy || record.decreaseConnectionCount(intent)) {
                boolean b = service.onUnbind(intent);
                if (destroy) {
                    service.onDestroy();
                    BlackBoxCore.getBActivityManager().onServiceDestroy(proxyIntent, BlackBoxCore.getUserId());
                    mService.remove(new Intent.FilterComparison(intent));
                }
                record.setRebind(true);

            }
        } catch (Throwable e) {
            e.printStackTrace();
        }
        return false;
    }

    public IBinder peekService(Intent intent) {
        ServiceRecord record = findRecord(intent);
        if (record == null) {
            return null;
        }
        return record.getBinder(intent);
    }

    public void stopService(Intent intent) {
        if (intent == null)
            return;
        ServiceRecord record = findRecord(intent);
        if (record == null)
            return;
        if (record.getService() != null) {
            boolean destroy = record.getStartId() > 0;
            try {
                if (destroy) {
                    mHandler.post(() -> record.getService().onDestroy());
                    BlackBoxCore.getBActivityManager().onServiceDestroy(intent, BlackBoxCore.getUserId());
                    mService.remove(new Intent.FilterComparison(intent));
                }
            } catch (Throwable e) {
                e.printStackTrace();
            }
        }
    }

    private ServiceRecord findRecord(Intent intent) {
        return mService.get(new Intent.FilterComparison(intent));
    }

    private Service getOrCreateService(ProxyServiceRecord proxyServiceRecord) {
        Intent intent = proxyServiceRecord.mServiceIntent;
        ServiceInfo serviceInfo = proxyServiceRecord.mServiceInfo;
        IBinder token = proxyServiceRecord.mToken;

        ServiceRecord record = findRecord(intent);
        if (record != null && record.getService() != null) {
            return record.getService();
        }
        Service service = BlackBoxCore.currentActivityThread().createService(serviceInfo, token);
        if (service == null)
            return null;
        record = new ServiceRecord();
        record.setService(service);
        mService.put(new Intent.FilterComparison(intent), record);
        return service;
    }
}
