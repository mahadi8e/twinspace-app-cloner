package top.niunaijun.blackbox.fake.service;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.Process;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * TwinSpace, 2026-12-01 (TS_ACCT): make the ACCOUNT_MANAGER
 * enforcement pass inside guest processes only.
 *
 * Why (log twinspace-log-20261201-192832.txt, 2026-12-01 19:28):
 * the IPermissionCheckerProxy IS installed in GMS (the sCache entry
 * is our binder) but addAccount still dies with
 * SecurityException: Access denied, requires ACCOUNT_MANAGER at
 * PermissionEnforcer.enforcePermission:146. PermProbe showed:
 *  - PermissionEnforcer is the plain AOSP class with only fields
 *    [ACCESS_DENIED:String, mContext:Context] -- no IPermissionChecker
 *    field, so it checks through mContext, not through the service.
 *  - permissionToOpCode(ACCOUNT_MANAGER) = -1 (OP_NONE), so the
 *    enforcer takes the mContext.checkPermission(permission, pid, uid)
 *    path, not the PermissionChecker path.
 *  - context.checkPermission(ACCOUNT_MANAGER) = -1 even though
 *    IActivityManagerProxy.checkPermission already returns GRANTED
 *    for ACCOUNT_MANAGER -- the Context check does not reach our
 *    IActivityManager hook.
 *  - PermissionChecker.checkPermissionForDataDelivery = 2 (hard deny)
 *    even with the proxy installed -- that path does not reach our
 *    hook either (its PermissionCheckerManager was bound before the
 *    hook, or the path is native).
 * So neither service hook can fix the enforcer. The fix is to patch
 * the enforcer itself: replace its private mContext with a
 * ContextWrapper that grants ACCOUNT_MANAGER and delegates the rest.
 *
 * Guest only -- installed from HookManager.init() under the
 * isBlackProcess() gate, never in Main or :black. Fallbacks (a)/(b)
 * run from AppServiceDispatcher.onBind for the GMS authenticator
 * only, when the in-process verify fails.
 */
public class PermissionEnforcerFix {
    public static final String TS_ACCT = "TS_ACCT";
    public static final String ACCOUNT_MANAGER = "android.permission.ACCOUNT_MANAGER";

    /** The enforcer instance we patched (the cached one from getSystemService). */
    public static Object sPatchedEnforcer = null;
    /** True once install() ran (whether or not it verified). */
    public static boolean sInstalled = false;
    /** True when the in-process verify (enforcePermission) passed. */
    public static boolean sVerifyOk = false;
    /** The service context's enforcer, patched in onBind (2026-12-01). */
    public static Object sServiceEnforcer = null;
    /** True when the service context's enforcer verified. */
    public static boolean sServiceVerifyOk = false;

    // ------------------------------------------------------------------
    // ContextWrapper that grants ACCOUNT_MANAGER only and delegates
    // everything else to the wrapped (original) context.
    // ------------------------------------------------------------------
    public static class GrantAccountManagerContext extends ContextWrapper {
        public GrantAccountManagerContext(Context base) {
            super(base);
        }

        private void logGrant(String via, int pid, int uid) {
            try {
                android.util.Log.d(TS_ACCT, "PermFix GRANT ACCOUNT_MANAGER via=" + via
                        + " pid=" + pid + " uid=" + uid
                        + " pkg=" + getPackageName()
                        + " callingUid=" + Binder.getCallingUid()
                        + " callingPid=" + Binder.getCallingPid());
            } catch (Throwable ignored) {
            }
        }

        @Override
        public int checkPermission(String permission, int pid, int uid) {
            if (ACCOUNT_MANAGER.equals(permission)) {
                logGrant("checkPermission", pid, uid);
                return PackageManager.PERMISSION_GRANTED;
            }
            return super.checkPermission(permission, pid, uid);
        }

        @Override
        public int checkCallingPermission(String permission) {
            if (ACCOUNT_MANAGER.equals(permission)) {
                logGrant("checkCallingPermission", Binder.getCallingPid(), Binder.getCallingUid());
                return PackageManager.PERMISSION_GRANTED;
            }
            return super.checkCallingPermission(permission);
        }

        @Override
        public int checkCallingOrSelfPermission(String permission) {
            if (ACCOUNT_MANAGER.equals(permission)) {
                logGrant("checkCallingOrSelfPermission", Binder.getCallingPid(), Binder.getCallingUid());
                return PackageManager.PERMISSION_GRANTED;
            }
            return super.checkCallingOrSelfPermission(permission);
        }

        @Override
        public int checkSelfPermission(String permission) {
            if (ACCOUNT_MANAGER.equals(permission)) {
                logGrant("checkSelfPermission", Process.myPid(), Process.myUid());
                return PackageManager.PERMISSION_GRANTED;
            }
            return super.checkSelfPermission(permission);
        }
    }

    // ------------------------------------------------------------------
    // Step 2 + 3: install at guest process init, verify in-process.
    // ------------------------------------------------------------------
    /** Install at guest process init. Idempotent. */
    public static void install(Context appContext) {
        if (sInstalled) {
            return;
        }
        sInstalled = true;
        try {
            if (appContext == null) {
                android.util.Log.d(TS_ACCT, "PermFix install skipped: appContext is null");
                return;
            }
            Object enforcer = getCachedEnforcer(appContext);
            if (enforcer == null) {
                android.util.Log.d(TS_ACCT, "PermFix install FAILED: no cached PermissionEnforcer");
                return;
            }
            patchEnforcerContext(enforcer);
            sPatchedEnforcer = enforcer;
            sVerifyOk = verify(enforcer);
        } catch (Throwable t) {
            android.util.Log.d(TS_ACCT, "PermFix install FAILED " + t);
        }
    }

    /** The cached PermissionEnforcer for this context (getSystemService). */
    public static Object getCachedEnforcer(Context ctx) {
        try {
            Object e = ctx.getSystemService("permission_enforcer");
            android.util.Log.d(TS_ACCT, "PermFix cached enforcer="
                    + (e == null ? "null" : e.getClass().getName() + "@" + System.identityHashCode(e)));
            return e;
        } catch (Throwable t) {
            android.util.Log.d(TS_ACCT, "PermFix getCachedEnforcer FAILED " + t);
            return null;
        }
    }

    /** Replace the enforcer's private mContext with our granting wrapper. */
    public static void patchEnforcerContext(Object enforcer) throws Exception {
        Class<?> c = enforcer.getClass();
        Field mContext = null;
        while (c != null && c != Object.class) {
            try {
                mContext = c.getDeclaredField("mContext");
                break;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        if (mContext == null) {
            throw new NoSuchFieldException("mContext not found on " + enforcer.getClass().getName());
        }
        mContext.setAccessible(true);
        Object oldCtx = mContext.get(enforcer);
        if (oldCtx instanceof GrantAccountManagerContext) {
            android.util.Log.d(TS_ACCT, "PermFix mContext already patched");
            return;
        }
        if (!(oldCtx instanceof Context)) {
            throw new IllegalStateException("mContext is not a Context: " + oldCtx);
        }
        GrantAccountManagerContext wrapper = new GrantAccountManagerContext((Context) oldCtx);
        setField(mContext, enforcer, wrapper);
        android.util.Log.d(TS_ACCT, "PermFix mContext patched enforcer=" + enforcer.getClass().getName()
                + " oldCtx=" + oldCtx.getClass().getName());
    }

    /**
     * 2026-12-01: patch the PermissionEnforcer for a GIVEN context and
     * verify it. The enforcer is per-Context (PermProbe 2026-12-01:
     * sameAsAppContext=false), so the app context's enforcer (patched
     * at init) is a different instance from the one the Stub uses.
     * Call this in onBind with the SERVICE context, before
     * service.onBind creates the Stub, so the Stub is created with
     * the patched enforcer. Returns true when the verify passed.
     */
    public static boolean patchContextEnforcer(Context ctx, String label) {
        try {
            if (ctx == null) {
                android.util.Log.d(TS_ACCT, "PermFix " + label + " enforcer skipped: context is null");
                return false;
            }
            Object enforcer = getCachedEnforcer(ctx);
            if (enforcer == null) {
                android.util.Log.d(TS_ACCT, "PermFix " + label + " enforcer FAILED: no cached PermissionEnforcer");
                return false;
            }
            // Already patched (same instance, or its mContext is our wrapper)?
            try {
                Class<?> c = enforcer.getClass();
                Field mContext = null;
                while (c != null && c != Object.class) {
                    try {
                        mContext = c.getDeclaredField("mContext");
                        break;
                    } catch (NoSuchFieldException e) {
                        c = c.getSuperclass();
                    }
                }
                if (mContext != null) {
                    mContext.setAccessible(true);
                    Object cur = mContext.get(enforcer);
                    if (cur instanceof GrantAccountManagerContext) {
                        android.util.Log.d(TS_ACCT, "PermFix " + label + " enforcer already patched");
                        boolean ok = verify(enforcer);
                        if ("service".equals(label)) {
                            sServiceEnforcer = enforcer;
                            sServiceVerifyOk = ok;
                        }
                        return ok;
                    }
                }
            } catch (Throwable ignored) {
            }
            patchEnforcerContext(enforcer);
            boolean ok = verify(enforcer);
            android.util.Log.d(TS_ACCT, "PermFix " + label + " enforcer patched verify=" + (ok ? "OK" : "FAILED"));
            if ("service".equals(label)) {
                sServiceEnforcer = enforcer;
                sServiceVerifyOk = ok;
            }
            return ok;
        } catch (Throwable t) {
            android.util.Log.d(TS_ACCT, "PermFix " + label + " enforcer FAILED " + t);
            return false;
        }
    }

    /**
     * 2026-12-01: also patch the SYSTEM context's enforcer (the Stub
     * may be created from ActivityThread's system context rather than
     * the service context). Best effort; failures are logged only.
     */
    public static boolean patchSystemEnforcer() {
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Object at = atClass.getMethod("currentActivityThread").invoke(null);
            if (at == null) {
                android.util.Log.d(TS_ACCT, "PermFix system enforcer skipped: no ActivityThread");
                return false;
            }
            Object sysCtx = atClass.getMethod("getSystemContext").invoke(at);
            if (!(sysCtx instanceof Context)) {
                android.util.Log.d(TS_ACCT, "PermFix system enforcer skipped: no system Context");
                return false;
            }
            return patchContextEnforcer((Context) sysCtx, "system");
        } catch (Throwable t) {
            android.util.Log.d(TS_ACCT, "PermFix system enforcer FAILED " + t);
            return false;
        }
    }

    /** In-process verify: enforcePermission must not throw for ACCOUNT_MANAGER. */
    public static boolean verify(Object enforcer) {
        try {
            if (enforcer == null) {
                android.util.Log.d(TS_ACCT, "PermFix verify FAILED: enforcer is null");
                return false;
            }
            Class<?> c = enforcer.getClass();
            Method m;
            try {
                // The pid/uid path the enforcer takes when
                // permissionToOpCode == OP_NONE (which it is for
                // ACCOUNT_MANAGER on this device). Declared (not just
                // public) so a non-public overload on this device is
                // still found.
                m = c.getDeclaredMethod("enforcePermission", String.class, int.class, int.class);
                m.setAccessible(true);
            } catch (NoSuchMethodException e) {
                android.util.Log.d(TS_ACCT, "PermFix verify FAILED: no enforcePermission(String,int,int) method");
                return false;
            }
            m.invoke(enforcer, ACCOUNT_MANAGER, Process.myPid(), Process.myUid());
            android.util.Log.d(TS_ACCT, "PermFix verify OK enforcePermission(ACCOUNT_MANAGER, pid, uid) did not throw");
            return true;
        } catch (Throwable t) {
            android.util.Log.d(TS_ACCT, "PermFix verify FAILED " + t);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // Step 4: fallbacks, tried in order when the verify fails.
    // Called from AppServiceDispatcher.onBind for the GMS
    // authenticator only, where the Stub binder is available.
    // ------------------------------------------------------------------
    /** Try the fallbacks in order; log each result. */
    public static void tryFallbacks(IBinder binder, Context ctx) {
        try {
            // If the guest-init install never ran (no context there),
            // retry it now with the service context.
            if (!sInstalled) {
                android.util.Log.d(TS_ACCT, "PermFix fallback: install never ran, retrying with service context");
                install(ctx);
            }
            // If the init patch verified AND this Stub already uses our
            // patched enforcer, there is nothing more to do.
            if (sVerifyOk && sPatchedEnforcer != null) {
                Object stubEnforcer = findStubEnforcer(binder, ctx);
                if (stubEnforcer == sPatchedEnforcer || stubEnforcer == sServiceEnforcer) {
                    android.util.Log.d(TS_ACCT, "PermFix fallback skipped: Stub already uses a patched enforcer");
                    return;
                }
                if (stubEnforcer != null) {
                    android.util.Log.d(TS_ACCT, "PermFix Stub uses a DIFFERENT enforcer (init patch did not reach it) -- applying fallback (a)");
                } else {
                    android.util.Log.d(TS_ACCT, "PermFix Stub enforcer not found -- applying fallback (a)");
                }
            } else {
                android.util.Log.d(TS_ACCT, "PermFix verify failed at init -- applying fallback (a)");
            }
            // (a) Patch the Stub's own enforcer field with the patched
            //     enforcer (or patch the Stub's own enforcer in place
            //     when there is no patched one yet). Searches the binder
            //     AND the service object (2026-12-01: the service holds
            //     the Transport/Stub as a field).
            boolean aOk = patchStubEnforcer(binder, ctx);
            Object patched = sPatchedEnforcer != null ? sPatchedEnforcer : sServiceEnforcer;
            if (aOk && patched != null && verify(patched)) {
                android.util.Log.d(TS_ACCT, "PermFix fallback (a) OK");
                sVerifyOk = true;
                return;
            }
            android.util.Log.d(TS_ACCT, "PermFix fallback (a) FAILED -- trying (b)");
            // (b) Replace the permission_enforcer fetcher so any
            //     enforcer created afterwards is already patched.
            boolean bOk = patchFetcherMap();
            if (bOk) {
                android.util.Log.d(TS_ACCT, "PermFix fallback (b) installed fetcher (only affects contexts that resolve the service afterwards; per-Context caches may still hold the old instance)");
            } else {
                android.util.Log.d(TS_ACCT, "PermFix fallback (b) FAILED");
            }
        } catch (Throwable t) {
            android.util.Log.d(TS_ACCT, "PermFix tryFallbacks FAILED " + t);
        }
    }

    /** (a) Set the Stub's PermissionEnforcer field to the patched enforcer. */
    public static boolean patchStubEnforcer(IBinder binder, Context serviceCtx) {
        try {
            Holder holder = findEnforcerField(binder, 0);
            if (holder == null && serviceCtx != null) {
                // 2026-12-01: the service holds the Transport/Stub as
                // a field -- search the service object too.
                holder = findEnforcerField(serviceCtx, 0);
            }
            if (holder == null) {
                android.util.Log.d(TS_ACCT, "PermFix (a) FAILED: no PermissionEnforcer field found on the Stub or the service");
                return false;
            }
            Object patched = sPatchedEnforcer != null ? sPatchedEnforcer : sServiceEnforcer;
            if (patched != null) {
                setField(holder.field, holder.owner, patched);
                android.util.Log.d(TS_ACCT, "PermFix (a) set Stub enforcer field to patched enforcer field=" + holder.field.getName() + " owner=" + holder.owner.getClass().getName());
                return true;
            }
            // No patched enforcer yet: patch the Stub's own enforcer
            // in place instead.
            Object stubEnforcer = holder.field.get(holder.owner);
            if (stubEnforcer == null) {
                android.util.Log.d(TS_ACCT, "PermFix (a) FAILED: Stub enforcer field is null");
                return false;
            }
            patchEnforcerContext(stubEnforcer);
            sPatchedEnforcer = stubEnforcer;
            android.util.Log.d(TS_ACCT, "PermFix (a) patched the Stub's own enforcer in place");
            return true;
        } catch (Throwable t) {
            android.util.Log.d(TS_ACCT, "PermFix (a) FAILED " + t);
            return false;
        }
    }

    /** Read the Stub's current PermissionEnforcer (or null). */
    public static Object findStubEnforcer(IBinder binder, Context serviceCtx) {
        try {
            Holder holder = findEnforcerField(binder, 0);
            if (holder == null && serviceCtx != null) {
                holder = findEnforcerField(serviceCtx, 0);
            }
            if (holder == null) return null;
            return holder.field.get(holder.owner);
        } catch (Throwable t) {
            return null;
        }
    }

    // A (field, owner) pair for the Stub's PermissionEnforcer field.
    private static class Holder {
        final Field field;
        final Object owner;

        Holder(Field field, Object owner) {
            this.field = field;
            this.owner = owner;
        }
    }

    /**
     * Find a field whose type is android.os.PermissionEnforcer, by
     * name or by type, walking the class hierarchy of the root object
     * and two levels of wrapper fields (the binder GMS returns may
     * wrap the Stub, and the service holds the Transport/Stub as a
     * field). Returns null when nothing is found.
     */
    private static Holder findEnforcerField(Object root, int depth) {
        if (root == null || depth > 2) {
            return null;
        }
        try {
            Class<?> enforcerClass = Class.forName("android.os.PermissionEnforcer");
            // 1. A PermissionEnforcer-typed field on this object itself.
            Class<?> c = root.getClass();
            while (c != null && c != Object.class) {
                for (Field f : c.getDeclaredFields()) {
                    if (enforcerClass.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        return new Holder(f, root);
                    }
                }
                c = c.getSuperclass();
            }
            if (depth == 2) {
                return null;
            }
            // 2. Deeper: look inside wrapper fields for a Stub-like
            //    object and recurse into it.
            Class<?> stubClass = null;
            try {
                stubClass = Class.forName("android.accounts.IAccountAuthenticator$Stub");
            } catch (Throwable ignored) {
            }
            c = root.getClass();
            while (c != null && c != Object.class) {
                for (Field f : c.getDeclaredFields()) {
                    if (f.getType().isPrimitive() || f.getType() == String.class) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        Object v = f.get(root);
                        if (v == null) continue;
                        if (stubClass != null && stubClass.isInstance(v)) {
                            Holder h = findEnforcerField(v, depth + 1);
                            if (h != null) return h;
                        }
                        String cn = v.getClass().getName();
                        if (cn.contains("Stub") || cn.contains("Transport") || cn.contains("Authenticator")) {
                            Holder h = findEnforcerField(v, depth + 1);
                            if (h != null) return h;
                        }
                    } catch (Throwable ignored) {
                    }
                }
                c = c.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * True if the object is a real ServiceFetcher: it has a method
     * named "getService". Used to tell a fetcher map apart from a
     * name-to-class-name map (whose values are Strings).
     */
    private static boolean hasGetService(Object o) {
        Class<?> c = o.getClass();
        while (c != null && c != Object.class) {
            for (Method m : c.getDeclaredMethods()) {
                if ("getService".equals(m.getName())) {
                    return true;
                }
            }
            for (Class<?> i : c.getInterfaces()) {
                for (Method m : i.getMethods()) {
                    if ("getService".equals(m.getName())) {
                        return true;
                    }
                }
            }
            c = c.getSuperclass();
        }
        return false;
    }

    /**
     * (b) Replace the "permission_enforcer" entry in the
     * system-service fetcher map with one returning the patched
     * enforcer. Tries ContextImpl.SYSTEM_SERVICE_FETCHERS first
     * (what ContextImpl.getSystemService consults), then
     * SystemServiceRegistry. 2026-12-01: on this realme Android 16
     * ContextImpl has NO SYSTEM_SERVICE_FETCHERS field and the
     * ServiceFetcher interface is NOT ContextImpl$ServiceFetcher, so
     * the proxy is built from the EXISTING fetcher's own interfaces
     * (whatever class they live in) instead of a hardcoded name, and
     * non-getService calls are delegated to the existing fetcher.
     */
    public static boolean patchFetcherMap() {
        try {
            Object patched = sPatchedEnforcer != null ? sPatchedEnforcer : sServiceEnforcer;
            if (patched == null) {
                android.util.Log.d(TS_ACCT, "PermFix (b) FAILED: no patched enforcer to return");
                return false;
            }
            Object fetchers = null;
            String where = null;
            try {
                Class<?> ctxImpl = Class.forName("android.app.ContextImpl");
                Field f = ctxImpl.getDeclaredField("SYSTEM_SERVICE_FETCHERS");
                f.setAccessible(true);
                fetchers = f.get(null);
                where = "ContextImpl.SYSTEM_SERVICE_FETCHERS";
            } catch (Throwable t) {
                android.util.Log.d(TS_ACCT, "PermFix (b) ContextImpl fetchers not found: " + t);
            }
            if (fetchers == null) {
                try {
                    Class<?> reg = Class.forName("android.app.SystemServiceRegistry");
                    for (Field f : reg.getDeclaredFields()) {
                        if (java.util.Map.class.isAssignableFrom(f.getType())) {
                            f.setAccessible(true);
                            Object v = f.get(null);
                            if (v instanceof java.util.Map && ((java.util.Map<?, ?>) v).containsKey("permission_enforcer")) {
                                // Only accept a map whose value is a real
                                // fetcher (has a getService method). The
                                // SYSTEM_SERVICE_CLASS_NAMES map also has
                                // this key, but its value is a class-name
                                // String, not a fetcher -- replacing it
                                // corrupts the class-name map.
                                Object cand = ((java.util.Map<?, ?>) v).get("permission_enforcer");
                                if (cand != null && hasGetService(cand)) {
                                    fetchers = v;
                                    where = "SystemServiceRegistry." + f.getName();
                                    break;
                                }
                                android.util.Log.d(TS_ACCT, "PermFix (b) skipping map SystemServiceRegistry." + f.getName()
                                        + ": permission_enforcer value is not a fetcher (class="
                                        + (cand == null ? "null" : cand.getClass().getName()) + ")");
                            }
                        }
                    }
                } catch (Throwable t) {
                    android.util.Log.d(TS_ACCT, "PermFix (b) SystemServiceRegistry fetchers not found: " + t);
                }
            }
            if (!(fetchers instanceof java.util.Map)) {
                android.util.Log.d(TS_ACCT, "PermFix (b) FAILED: no fetcher map found");
                return false;
            }
            @SuppressWarnings("unchecked")
            java.util.Map<Object, Object> map = (java.util.Map<Object, Object>) fetchers;
            Object existing = map.get("permission_enforcer");
            if (existing == null) {
                android.util.Log.d(TS_ACCT, "PermFix (b) FAILED: no existing permission_enforcer fetcher to copy interfaces from");
                return false;
            }
            if (!hasGetService(existing)) {
                android.util.Log.d(TS_ACCT, "PermFix (b) FAILED: existing permission_enforcer value is not a fetcher (class=" + existing.getClass().getName() + "); refusing to replace");
                return false;
            }
            // Collect every interface the existing fetcher implements
            // (walking its class hierarchy), so the proxy is
            // type-compatible whatever the interface is called here.
            java.util.LinkedHashSet<Class<?>> ifaces = new java.util.LinkedHashSet<>();
            Class<?> ec = existing.getClass();
            while (ec != null && ec != Object.class) {
                for (Class<?> i : ec.getInterfaces()) {
                    ifaces.add(i);
                }
                ec = ec.getSuperclass();
            }
            if (ifaces.isEmpty()) {
                android.util.Log.d(TS_ACCT, "PermFix (b) FAILED: existing fetcher implements no interface (class=" + existing.getClass().getName() + ")");
                return false;
            }
            final Object existingFetcher = existing;
            final Object patchedEnforcer = patched;
            Object fetcher = Proxy.newProxyInstance(
                    existing.getClass().getClassLoader(),
                    ifaces.toArray(new Class<?>[0]),
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                            if ("getService".equals(method.getName())) {
                                return patchedEnforcer;
                            }
                            return method.invoke(existingFetcher, args);
                        }
                    });
            map.put("permission_enforcer", fetcher);
            android.util.Log.d(TS_ACCT, "PermFix (b) replaced permission_enforcer fetcher in " + where
                    + " existingFetcher=" + existing.getClass().getName()
                    + " interfaces=" + ifaces);
            return true;
        } catch (Throwable t) {
            android.util.Log.d(TS_ACCT, "PermFix (b) FAILED " + t);
            return false;
        }
    }

    /**
     * Set a field reflectively. The field may be final: try a plain
     * setAccessible + set first; if that fails, clear the FINAL bit
     * on the Field's modifiers and retry.
     */
    private static void setField(Field field, Object owner, Object value) throws Exception {
        field.setAccessible(true);
        try {
            field.set(owner, value);
            return;
        } catch (IllegalAccessException e) {
            // The field may be final -- clear the FINAL modifier and retry.
            try {
                Field modifiers = Field.class.getDeclaredField("modifiers");
                modifiers.setAccessible(true);
                modifiers.setInt(field, field.getModifiers() & ~java.lang.reflect.Modifier.FINAL);
                field.set(owner, value);
                android.util.Log.d(TS_ACCT, "PermFix setField via modifiers trick field=" + field.getName());
                return;
            } catch (Throwable t2) {
                throw e;
            }
        }
    }
}
