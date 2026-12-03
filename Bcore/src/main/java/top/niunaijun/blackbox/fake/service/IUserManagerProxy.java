package top.niunaijun.blackbox.fake.service;

import android.content.Context;

import java.lang.reflect.Method;
import java.util.ArrayList;

import black.android.content.pm.BRUserInfo;
import black.android.os.BRIUserManagerStub;
import black.android.os.BRServiceManager;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.fake.hook.BinderInvocationStub;
import top.niunaijun.blackbox.fake.hook.MethodHook;
import top.niunaijun.blackbox.fake.hook.ProxyMethod;


public class IUserManagerProxy extends BinderInvocationStub {
    public IUserManagerProxy() {
        super(BRServiceManager.get().getService(Context.USER_SERVICE));
    }

    @Override
    protected Object getWho() {
        return BRIUserManagerStub.get().asInterface(BRServiceManager.get().getService(Context.USER_SERVICE));
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        replaceSystemService(Context.USER_SERVICE);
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

    @ProxyMethod("getApplicationRestrictionsForUser")
    public static class GetApplicationRestrictionsForUser extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            // There are no app restrictions inside the virtual space.
            // Return an empty Bundle instead of forwarding to the real
            // UserManagerService, which rejects the call for non-system
            // callers ("Only system may: get application restrictions
            // for other user/app ..."). GMS's authenticator calls this
            // during addAccount and turns the rejection into
            // "addAccount failed" (AuthenticatorException, code 1).
            android.util.Log.d("TS_ACCT", "IUserManagerProxy getApplicationRestrictionsForUser pkg="
                    + (args != null && args.length > 0 ? args[0] : "?")
                    + " -> empty Bundle (no restrictions)");
            return new android.os.Bundle();
        }
    }

    @ProxyMethod("getUserInfo")
    public static class GetUserInfo extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            // The real UserManagerService rejects getUserInfo for
            // non-system callers ("You either need MANAGE_USERS,
            // CREATE_USERS, or QUERY_USERS permission to: query user").
            // GMS's AccountIntroChimeraActivity calls
            // UserManager.isMainUser() during onCreate, which needs
            // this, and the rejection crashes the activity. Return the
            // virtual primary user, so isMainUser() is true.
            int userId = (args != null && args.length > 0 && args[0] instanceof Integer)
                    ? (Integer) args[0] : BActivityThread.getUserId();
            android.util.Log.d("TS_ACCT", "IUserManagerProxy getUserInfo userId=" + userId
                    + " -> primary UserInfo");
            return BRUserInfo.get()._new(userId, "BlackBox", BRUserInfo.get().FLAG_PRIMARY());
        }
    }

    @ProxyMethod("getProfileParent")
    public static class GetProfileParent extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            Object blackBox = BRUserInfo.get()._new(BActivityThread.getUserId(), "BlackBox", BRUserInfo.get().FLAG_PRIMARY());
            return blackBox;
        }
    }

    @ProxyMethod("getSeedAccountOptions")
    public static class GetSeedAccountOptions extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            // ROOT CAUSE #10: GMS's AccountIntro (PreAddAccountState) calls
            // UserManager.getSeedAccountOptions() during the add-account
            // flow, and the real UserManagerService rejects it for
            // non-system callers ("You need MANAGE_USERS permission to:
            // Cannot get seed account information"), crashing the GMS.ui
            // process. There are no seed accounts in the virtual space,
            // so return null — the same value the real system returns
            // for a device with no seed accounts, which GMS handles.
            android.util.Log.d("TS_ACCT", "IUserManagerProxy getSeedAccountOptions -> null (no seed accounts)");
            return null;
        }
    }

    @ProxyMethod("getUsers")
    public static class getUsers extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            return new ArrayList<>();
        }
    }
}
