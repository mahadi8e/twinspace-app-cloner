package top.niunaijun.blackbox.core;

import android.accounts.AuthenticatorDescription;
import android.content.pm.PackageManager;
import android.os.Looper;
import android.os.RemoteException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.system.pm.IBPackageManagerService;
import top.niunaijun.blackbox.entity.pm.InstallResult;
import top.niunaijun.blackbox.fake.frameworks.BAccountManager;
import top.niunaijun.blackbox.fake.frameworks.BlackManager;


public class GmsCore {

    private static final HashSet<String> GOOGLE_APP = new HashSet<>();
    private static final HashSet<String> GOOGLE_SERVICE = new HashSet<>();
    public static final String GMS_PKG = "com.google.android.gms";
    public static final String GSF_PKG = "com.google.android.gsf";
    public static final String VENDING_PKG = "com.android.vending";

    static {
        GOOGLE_APP.add(VENDING_PKG);
        GOOGLE_APP.add("com.google.android.play.games");
        GOOGLE_APP.add("com.google.android.wearable.app");
        GOOGLE_APP.add("com.google.android.wearable.app.cn");

        
        GOOGLE_SERVICE.add(GMS_PKG);
        GOOGLE_SERVICE.add(GSF_PKG);
        GOOGLE_SERVICE.add("com.google.android.gsf.login");
        GOOGLE_SERVICE.add("com.google.android.backuptransport");
        GOOGLE_SERVICE.add("com.google.android.backup");
        GOOGLE_SERVICE.add("com.google.android.configupdater");
        GOOGLE_SERVICE.add("com.google.android.syncadapters.contacts");
        GOOGLE_SERVICE.add("com.google.android.feedback");
        GOOGLE_SERVICE.add("com.google.android.onetimeinitializer");
        GOOGLE_SERVICE.add("com.google.android.partnersetup");
        GOOGLE_SERVICE.add("com.google.android.setupwizard");
        GOOGLE_SERVICE.add("com.google.android.syncadapters.calendar");
    }

    // The login service is part of Play services on many modern devices.
    private static final String OPTIONAL_LOGIN = "com.google.android.gsf.login";
    private static final String[] MANAGED = {GSF_PKG, GMS_PKG, VENDING_PKG, OPTIONAL_LOGIN};
    private static final String SPACE_UNAVAILABLE = "Cannot check this space. Reopen GMS Manager and retry.";

    public static boolean isGoogleService(String packageName) {
        return GOOGLE_SERVICE.contains(packageName);
    }

    public static boolean isGoogleAppOrService(String str) {
        return GOOGLE_APP.contains(str) || GOOGLE_SERVICE.contains(str);
    }

    // Read the actual Space. The general isInstalled fallback can answer
    // from the phone's PackageManager when the virtual service is offline.
    private static boolean complete(IBPackageManagerService space, int userId) throws RemoteException {
        return space.isInstalled(GSF_PKG, userId) && space.isInstalled(GMS_PKG, userId)
                && space.isInstalled(VENDING_PKG, userId);
    }

    public static synchronized InstallResult installGApps(int userId) {
        // Both setup entry points use workers. When the binder drops, make
        // one fresh, idempotent plan after BlackManager permits reconnection.
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                InstallResult result = installMissing(userId);
                if (result != null) return result;
            } catch (RemoteException disconnected) {
                android.util.Log.w("GmsCore", "GMS_SETUP_DISCONNECTED");
            } catch (RuntimeException failed) {
                android.util.Log.e("GmsCore", "GMS_SETUP_EXCEPTION");
                break;
            }
            if (attempt != 0 || Looper.myLooper() == Looper.getMainLooper()) break;
            android.util.Log.w("GmsCore", "GMS_SETUP_RECONNECT");
            try {
                Thread.sleep(BlackManager.RETRY_TIMEOUT_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return new InstallResult().installError(SPACE_UNAVAILABLE);
    }

    // Null denotes lost contact with the Space. Do not retry a rejected APK.
    private static InstallResult installMissing(int userId) throws RemoteException {
        IBPackageManagerService space = BlackBoxCore.getBPackageManager().getServiceWithFallback();
        if (space == null) return null;

        // Check the entire plan before changing the Space. Preserve existing
        // apps and their data even if an install fails partway through.
        List<String> missing = new ArrayList<>();
        PackageManager host = BlackBoxCore.getContext().getPackageManager();
        for (String pkg : MANAGED) {
            if (space.isInstalled(pkg, userId)) continue;
            try {
                host.getApplicationInfo(pkg, 0);
                missing.add(pkg);
            } catch (PackageManager.NameNotFoundException e) {
                if (!OPTIONAL_LOGIN.equals(pkg)) {
                    return new InstallResult().installError(pkg, "Host is missing " + pkg);
                }
            }
        }
        for (String pkg : missing) {
            if (space.isInstalled(pkg, userId)) continue;
            InstallResult result = BlackBoxCore.get().installPackageAsUser(pkg, userId);
            if (result == null) return null;
            if (!result.success) {
                android.util.Log.e("GmsCore", "GMS_SETUP_REJECTED " + pkg);
                return result;
            }
        }
        if (!complete(space, userId)) {
            android.util.Log.w("GmsCore", "GMS_SETUP_INCOMPLETE");
            return new InstallResult().installError(SPACE_UNAVAILABLE);
        }
        logAuthenticatorSelfCheck();
        return new InstallResult();
    }

    /**
     * TwinSpace, 2026-11-27: self-check after a GMS install -- log
     * whether the in-VA authenticator cache actually contains
     * com.google. If it does not, tapping "Sign in" in the cloned
     * Play Store will do nothing (addAccount fails with "bind
     * failure") no matter what else installed fine. (Tag TS_ACCT, so
     * it appears in the same logcat filter as the sign-in trace.)
     *
     * Correction 2026-11-27: this runs in the MAIN process, so the old
     * code's static BAccountManagerService.getCachedAuthenticatorTypes()
     * read the main process's own empty singleton and always reported
     * MISSING -- a false negative. Ask the :black server over the
     * binder instead (BAccountManager.get().getAuthenticatorTypes()).
     */
    private static void logAuthenticatorSelfCheck() {
        try {
            AuthenticatorDescription[] descs = BAccountManager.get().getAuthenticatorTypes();
            List<String> types = new ArrayList<>();
            if (descs != null) {
                for (AuthenticatorDescription desc : descs) {
                    if (desc != null && desc.type != null) {
                        types.add(desc.type);
                    }
                }
            }
            if (types.contains("com.google")) {
                android.util.Log.d("TS_ACCT", "GmsCore self-check: com.google authenticator FOUND after GMS install (" + types + ")");
            } else {
                android.util.Log.e("TS_ACCT", "GmsCore self-check: com.google authenticator MISSING after GMS install; cached types: " + types + " -- Play Store Sign in will not work");
            }
        } catch (Throwable t) {
            android.util.Log.e("TS_ACCT", "GmsCore self-check failed: " + t);
        }
    }

    public static synchronized boolean uninstallGApps(int userId) {
        try {
            IBPackageManagerService space = BlackBoxCore.getBPackageManager().getServiceWithFallback();
            if (space == null) return false;
            for (String pkg : MANAGED) {
                if (space.isInstalled(pkg, userId)) {
                    BlackBoxCore.get().uninstallPackageAsUser(pkg, userId);
                }
            }
            for (String pkg : MANAGED) {
                if (space.isInstalled(pkg, userId)) return false;
            }
            return true;
        } catch (RemoteException | RuntimeException unavailable) {
            return false;
        }
    }

    public static boolean isSupportGms() {
        try {
            BlackBoxCore.getPackageManager().getPackageInfo(GMS_PKG, 0);
            return true;
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        return false;
    }

    public static boolean isInstalledGoogleService(int userId) {
        try {
            IBPackageManagerService space = BlackBoxCore.getBPackageManager().getServiceWithFallback();
            return space != null && complete(space, userId);
        } catch (RemoteException | RuntimeException unavailable) {
            return false;
        }
    }
}
