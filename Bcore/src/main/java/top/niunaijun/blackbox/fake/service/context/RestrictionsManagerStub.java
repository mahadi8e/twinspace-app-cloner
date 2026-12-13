package top.niunaijun.blackbox.fake.service.context;

import android.content.Context;

import java.lang.reflect.Method;

import black.android.content.BRIRestrictionsManagerStub;
import black.android.os.BRServiceManager;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.fake.hook.BinderInvocationStub;
import top.niunaijun.blackbox.fake.hook.MethodHook;
import top.niunaijun.blackbox.fake.hook.ProxyMethod;


public class RestrictionsManagerStub extends BinderInvocationStub {

    public RestrictionsManagerStub() {
        super(BRServiceManager.get().getService(Context.RESTRICTIONS_SERVICE));
    }

    @Override
    protected Object getWho() {
        return BRIRestrictionsManagerStub.get().asInterface(BRServiceManager.get().getService(Context.RESTRICTIONS_SERVICE));
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        replaceSystemService(Context.RESTRICTIONS_SERVICE);
    }

    @Override
    public boolean isBadEnv() {
        return false;
    }

    @ProxyMethod("getApplicationRestrictions")
    public static class GetApplicationRestrictions extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            args[0] = BlackBoxCore.getHostPkg();
            return method.invoke(who, args);
        }
    }

    @ProxyMethod("getApplicationRestrictionsPerAdminForUser")
    public static class GetApplicationRestrictionsPerAdminForUser extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            // ROOT CAUSE #12: the newer GMS (26.48.32) authenticator calls
            // RestrictionsManager.getApplicationRestrictionsPerAdmin()
            // during addAccount, which reaches
            // IRestrictionsManager.getApplicationRestrictionsPerAdminForUser.
            // Forwarding it to the real RestrictionsManagerService is
            // rejected for non-system callers ("Only system may: get
            // application restrictions for other user/app ..."), and GMS
            // turns that into "addAccount failed" (AuthenticatorException,
            // code 1) before the sign-in UI ever opens. There are no
            // device-admin restrictions in the virtual space, so return
            // an empty list (List<Bundle>, one entry per admin).
            android.util.Log.d("TS_ACCT", "RestrictionsManagerStub getApplicationRestrictionsPerAdminForUser -> empty list (no restrictions)");
            return new java.util.ArrayList<>();
        }
    }
}
