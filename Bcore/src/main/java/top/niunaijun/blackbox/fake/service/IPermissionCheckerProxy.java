package top.niunaijun.blackbox.fake.service;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Map;

import top.niunaijun.blackbox.fake.hook.IInjectHook;

/**
 * TwinSpace, 2026-11-30 (TS_ACCT): the GMS authenticator's addAccount is
 * rejected inside the GMS guest process by android.os.PermissionEnforcer
 * ("Access denied, requires: android.permission.ACCOUNT_MANAGER").
 * IAccountAuthenticator.addAccount is oneway, so that SecurityException
 * never reaches TwinSpace -- addAccount "RETURNED" and no onResult/onError
 * ever arrives. The AIDL @EnforcePermission check goes through
 * PermissionEnforcer -> PermissionChecker -> the "permission_checker"
 * binder service (IPermissionChecker), NOT through
 * ActivityManager.checkPermission (which IActivityManagerProxy already
 * auto-grants for ACCOUNT_MANAGER). So this proxies the
 * "permission_checker" binder in guest processes only: it returns
 * PERMISSION_GRANTED for android.permission.ACCOUNT_MANAGER (and only
 * that permission) and delegates everything else to the real service.
 * Nothing else is changed. Guest processes only -- HookManager installs
 * it only when isBlackProcess() is true, never in Main or :black.
 *
 * Implementation notes (no compile-time reference to the @hide
 * android.permission.IPermissionChecker interface, and no raw Binder
 * transact parsing, so it is not tied to one AIDL revision):
 * - the real service is obtained via IPermissionChecker$Stub.asInterface
 *   (reflection);
 * - a java.lang.reflect.Proxy implements IPermissionChecker and intercepts
 *   checkPermission by name; its first arg is always the permission
 *   string, so the grant test is version-agnostic;
 * - a Binder whose queryLocalInterface returns that proxy is put into
 *   android.os.ServiceManager.sCache for "permission_checker", so
 *   IPermissionChecker.Stub.asInterface(...) hands out the proxy;
 * - direct transact callers are forwarded to the real binder untouched.
 */
public class IPermissionCheckerProxy implements IInjectHook {
    private static final String TAG = "TS_ACCT";
    private static final String PERMISSION_CHECKER_SERVICE = "permission_checker";
    private static final String IPERMISSION_CHECKER_DESCRIPTOR = "android.permission.IPermissionChecker";
    private static final String ACCOUNT_MANAGER = "android.permission.ACCOUNT_MANAGER";

    private static volatile boolean sInstalled = false;
    private static volatile IBinder sProxyBinder = null;

    @Override
    public void injectHook() {
        try {
            install();
        } catch (Throwable t) {
            sInstalled = false;
            Log.e(TAG, "IPermissionCheckerProxy install FAILED " + t);
        }
    }

    @Override
    public boolean isBadEnv() {
        try {
            if (!sInstalled || sProxyBinder == null) {
                return true;
            }
            return currentBinder() != sProxyBinder;
        } catch (Throwable t) {
            return true;
        }
    }

    private void install() throws Exception {
        IBinder realBinder = ServiceManager.getService(PERMISSION_CHECKER_SERVICE);
        if (realBinder == null) {
            Log.e(TAG, "IPermissionCheckerProxy no permission_checker service");
            return;
        }
        if (realBinder == sProxyBinder) {
            sInstalled = true;
            return;
        }

        Class<?> checkerClass = Class.forName("android.permission.IPermissionChecker");
        Class<?> stubClass = Class.forName("android.permission.IPermissionChecker$Stub");
        Method asInterface = stubClass.getMethod("asInterface", IBinder.class);
        final Object realService = asInterface.invoke(null, realBinder);
        if (realService == null) {
            Log.e(TAG, "IPermissionCheckerProxy asInterface returned null");
            return;
        }

        final Object proxyService = Proxy.newProxyInstance(
                checkerClass.getClassLoader(),
                new Class<?>[]{checkerClass},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        if ("checkPermission".equals(method.getName())
                                && args != null && args.length > 0
                                && ACCOUNT_MANAGER.equals(args[0])) {
                            logGrant(args);
                            return 0; // IPermissionChecker.PERMISSION_GRANTED
                        }
                        try {
                            return method.invoke(realService, args);
                        } catch (Throwable t) {
                            Throwable cause = t.getCause();
                            throw (cause != null ? cause : t);
                        }
                    }
                });

        final Object proxyServiceFinal = proxyService;
        Binder proxyBinder = new Binder() {
            @Override
            public IInterface queryLocalInterface(String descriptor) {
                if (IPERMISSION_CHECKER_DESCRIPTOR.equals(descriptor)) {
                    return (IInterface) proxyServiceFinal;
                }
                return super.queryLocalInterface(descriptor);
            }

            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                return realBinder.transact(code, data, reply, flags);
            }
        };

        replaceServiceManagerCache(proxyBinder);
        sProxyBinder = proxyBinder;
        sInstalled = true;
        Log.d(TAG, "IPermissionCheckerProxy installed permission_checker proxy=" + proxyBinder.getClass().getName());
    }

    private static void logGrant(Object[] args) {
        String pkg = null;
        int uid = -1;
        try {
            if (args.length > 1 && args[1] != null) {
                Object src = args[1]; // AttributionSourceState
                try {
                    Method m = src.getClass().getMethod("getUid");
                    Object v = m.invoke(src);
                    if (v instanceof Integer) uid = (Integer) v;
                } catch (Throwable ignored) {
                }
                try {
                    Method m = src.getClass().getMethod("getPackageName");
                    Object v = m.invoke(src);
                    if (v instanceof String) pkg = (String) v;
                } catch (Throwable ignored) {
                }
                if (uid == -1) {
                    try {
                        Field f = src.getClass().getDeclaredField("uid");
                        f.setAccessible(true);
                        Object v = f.get(src);
                        if (v instanceof Integer) uid = (Integer) v;
                    } catch (Throwable ignored) {
                    }
                }
                if (pkg == null) {
                    try {
                        Field f = src.getClass().getDeclaredField("packageName");
                        f.setAccessible(true);
                        Object v = f.get(src);
                        if (v instanceof String) pkg = (String) v;
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        Log.d(TAG, "IPermissionCheckerProxy GRANT " + ACCOUNT_MANAGER
                + " package=" + pkg + " uid=" + uid
                + " callingUid=" + Binder.getCallingUid()
                + " callingPid=" + Binder.getCallingPid());
    }

    private static IBinder currentBinder() throws Exception {
        Field cacheField = ServiceManager.class.getDeclaredField("sCache");
        cacheField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, IBinder> cache = (Map<String, IBinder>) cacheField.get(null);
        return cache == null ? null : cache.get(PERMISSION_CHECKER_SERVICE);
    }

    private static void replaceServiceManagerCache(IBinder proxyBinder) throws Exception {
        Field cacheField = ServiceManager.class.getDeclaredField("sCache");
        cacheField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, IBinder> cache = (Map<String, IBinder>) cacheField.get(null);
        if (cache == null) {
            throw new IllegalStateException("ServiceManager.sCache is null");
        }
        cache.put(PERMISSION_CHECKER_SERVICE, proxyBinder);
    }
}
