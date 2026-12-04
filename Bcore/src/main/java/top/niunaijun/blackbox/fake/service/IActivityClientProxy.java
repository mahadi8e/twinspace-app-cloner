package top.niunaijun.blackbox.fake.service;

import android.app.Activity;
import android.app.ActivityManager;
import android.os.IBinder;
import android.util.Log;

import java.lang.reflect.Method;

import black.android.app.BRActivityClient;
import black.android.util.BRSingleton;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.fake.frameworks.BActivityManager;
import top.niunaijun.blackbox.fake.hook.ClassInvocationStub;
import top.niunaijun.blackbox.fake.hook.MethodHook;
import top.niunaijun.blackbox.fake.hook.ProxyMethod;
import top.niunaijun.blackbox.fake.hook.ScanClass;
import top.niunaijun.blackbox.utils.compat.TaskDescriptionCompat;


@ScanClass(ActivityManagerCommonProxy.class)
public class IActivityClientProxy extends ClassInvocationStub {
    public static final String TAG = "IActivityClientProxy";
    private final Object who;

    public IActivityClientProxy(Object who) {
        this.who = who;
    }

    @Override
    protected Object getWho() {
        if (who != null) {
            return who;
        }
        Object instance = BRActivityClient.get().getInstance();
        Object singleton = BRActivityClient.get(instance).INTERFACE_SINGLETON();
        return BRSingleton.get(singleton).get();
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        Object instance = BRActivityClient.get().getInstance();
        Object singleton = BRActivityClient.get(instance).INTERFACE_SINGLETON();
        BRSingleton.get(singleton)._set_mInstance(proxyInvocation);
    }

    @Override
    public boolean isBadEnv() {
        return false;
    }

    @Override
    public Object getProxyInvocation() {
        return super.getProxyInvocation();
    }

    @Override
    public void onlyProxy(boolean o) {
        super.onlyProxy(o);
    }

    @ProxyMethod("finishActivity")
    public static class FinishActivity extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            IBinder token = (IBinder) args[0];
            BActivityManager.get().onFinishActivity(token);
            return method.invoke(who, args);
        }
    }

    @ProxyMethod("activityResumed")
    public static class ActivityResumed extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            IBinder token = (IBinder) args[0];
            BActivityManager.get().onActivityResumed(token);
            return method.invoke(who, args);
        }
    }

    @ProxyMethod("activityDestroyed")
    public static class ActivityDestroyed extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            IBinder token = (IBinder) args[0];
            BActivityManager.get().onActivityDestroyed(token);
            return method.invoke(who, args);
        }
    }

    
    @ProxyMethod("setTaskDescription")
    public static class SetTaskDescription extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            ActivityManager.TaskDescription td = (ActivityManager.TaskDescription) args[1];
            args[1] = TaskDescriptionCompat.fix(td);
            return method.invoke(who, args);
        }
    }

    // ROOT CAUSE #9: GMS's AccountIntroChimeraActivity sanitizes its
    // privileged extras when the launcher is TwinSpace ("untrusted
    // launcher"), so the AddAccount UI finishes without progressing.
    // Activity.getLaunchedFromPackage() reads the launcher back from the
    // system server via IActivityClientController, and the real system
    // records TwinSpace (the :black process makes the real startActivity
    // call). The callingPackage cannot be changed to the guest's package
    // — the real system rejects it ("package=... does not belong to
    // uid=10417") and BlackBox's own IActivityManagerProxy swallows that
    // SecurityException, so the launch silently fails (the previous
    // callingPackage attempt is reverted). Answer the query here, in the
    // guest process: the activity's own package is its launcher from the
    // guest's point of view, which GMS trusts. Falls back to the real
    // call if the activity cannot be resolved.
    @ProxyMethod("getLaunchedFromPackage")
    public static class GetLaunchedFromPackage extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            IBinder token = (args != null && args.length > 0 && args[0] instanceof IBinder) ? (IBinder) args[0] : null;
            if (token != null) {
                try {
                    Activity activity = BActivityThread.getActivityByToken(token);
                    if (activity != null) {
                        String pkg = activity.getPackageName();
                        Log.d("TS_ACCT", "IActivityClientProxy getLaunchedFromPackage -> " + pkg);
                        return pkg;
                    }
                } catch (Throwable ignored) {
                }
            }
            // Diagnostic: log the fallback so the next log shows whether
            // this hook is called but cannot resolve the activity.
            Log.d("TS_ACCT", "IActivityClientProxy getLaunchedFromPackage fallback (activity not resolved)");
            return method.invoke(who, args);
        }
    }

    @ProxyMethod("getLaunchedFromUid")
    public static class GetLaunchedFromUid extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            IBinder token = (args != null && args.length > 0 && args[0] instanceof IBinder) ? (IBinder) args[0] : null;
            if (token != null) {
                try {
                    Activity activity = BActivityThread.getActivityByToken(token);
                    if (activity != null) {
                        int uid = activity.getApplicationInfo().uid;
                        Log.d("TS_ACCT", "IActivityClientProxy getLaunchedFromUid -> " + uid);
                        return uid;
                    }
                } catch (Throwable ignored) {
                }
            }
            Log.d("TS_ACCT", "IActivityClientProxy getLaunchedFromUid fallback (activity not resolved)");
            return method.invoke(who, args);
        }
    }

    // ROOT CAUSE #9 (continued): AccountIntro STILL sanitizes even though
    // getLaunchedFromPackage() is answered with the guest's package on
    // BOTH the IActivityClientController and IActivityManager paths (the
    // IActivityManager hook never fires — GMS never calls it here). The
    // AndroidUtils warning proves GMS reads getCallingPackage() too
    // ("mismatch between getCallingPackage com.android.vending and
    // getLaunchedFromPackage com.google.android.gms"), and AccountIntro's
    // sanitization check uses the CALLING package, not the launched-from
    // package. AccountIntro is launched via plain startActivity from
    // UnpackingRedirectActivity, and realStartActivityLocked always
    // passes the host package as the callingPackage to the real AMS, so
    // the real system answers getCallingPackage() with
    // com.twinspace.cloner (untrusted). Answer it in the guest too:
    // the activity's own package (its caller is a GMS activity in the
    // sign-in flow, so the guest's own package is the trusted answer).
    // Same for getCallingActivity (a ComponentName whose package is the
    // activity's own package). Falls back to the real call if the
    // activity cannot be resolved. (AOSP android16:
    // IActivityClientController.aidl has getCallingPackage/getCallingActivity.)
    @ProxyMethod("getCallingPackage")
    public static class GetCallingPackage extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            IBinder token = (args != null && args.length > 0 && args[0] instanceof IBinder) ? (IBinder) args[0] : null;
            if (token != null) {
                try {
                    Activity activity = BActivityThread.getActivityByToken(token);
                    if (activity != null) {
                        String pkg = activity.getPackageName();
                        Log.d("TS_ACCT", "IActivityClientProxy getCallingPackage -> " + pkg);
                        return pkg;
                    }
                } catch (Throwable ignored) {
                }
            }
            Log.d("TS_ACCT", "IActivityClientProxy getCallingPackage fallback (activity not resolved)");
            return method.invoke(who, args);
        }
    }

    @ProxyMethod("getCallingActivity")
    public static class GetCallingActivity extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            IBinder token = (args != null && args.length > 0 && args[0] instanceof IBinder) ? (IBinder) args[0] : null;
            if (token != null) {
                try {
                    Activity activity = BActivityThread.getActivityByToken(token);
                    if (activity != null) {
                        android.content.ComponentName cn = new android.content.ComponentName(activity.getPackageName(), activity.getClass().getName());
                        Log.d("TS_ACCT", "IActivityClientProxy getCallingActivity -> " + cn);
                        return cn;
                    }
                } catch (Throwable ignored) {
                }
            }
            Log.d("TS_ACCT", "IActivityClientProxy getCallingActivity fallback (activity not resolved)");
            return method.invoke(who, args);
        }
    }
}
