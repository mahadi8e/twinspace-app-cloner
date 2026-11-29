package top.niunaijun.blackbox.core.system.accounts;

import android.accounts.AbstractAccountAuthenticator;
import android.accounts.Account;
import android.accounts.AccountManager;
import android.accounts.AuthenticatorDescription;
import android.accounts.IAccountAuthenticator;
import android.accounts.IAccountAuthenticatorResponse;
import android.accounts.IAccountManagerResponse;
import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.content.res.Resources;
import android.content.res.TypedArray;
import android.content.res.XmlResourceParser;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.RemoteException;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.util.Log;
import android.util.Xml;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.util.AtomicFile;
import androidx.core.util.Preconditions;

import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import black.com.android.internal.BRRstyleable;
import black.com.android.internal.RstyleableStatic;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.BProcessManagerService;
import top.niunaijun.blackbox.core.system.ISystemService;
import top.niunaijun.blackbox.core.system.ProcessRecord;
import top.niunaijun.blackbox.core.system.pm.BPackageManagerService;
import top.niunaijun.blackbox.core.system.pm.PackageMonitor;
import top.niunaijun.blackbox.core.system.user.BUserHandle;
import top.niunaijun.blackbox.core.system.user.BUserInfo;
import top.niunaijun.blackbox.core.system.user.BUserManagerService;
import top.niunaijun.blackbox.utils.ArrayUtils;
import top.niunaijun.blackbox.utils.CloseUtils;
import top.niunaijun.blackbox.utils.FileUtils;
import top.niunaijun.blackbox.utils.Slog;
import top.niunaijun.blackbox.utils.compat.AccountManagerCompat;


@SuppressLint("InlinedApi")
public class BAccountManagerService extends IBAccountManagerService.Stub implements ISystemService , PackageMonitor {
    private static final String TAG = "AccountManagerService";
    // TwinSpace, 2026-11-27: step-by-step trace tag for the Google
    // sign-in path (addAccount -> bind -> authenticator -> response).
    // One line per step; failures log the exception here.
    private static final String TS_ACCT = "TS_ACCT";

    private static BAccountManagerService sService = new BAccountManagerService();

    private static final Account[] EMPTY_ACCOUNT_ARRAY = new Account[]{};

    
    private static final int MESSAGE_TIMED_OUT = 3;

    // TwinSpace, 2026-11-29 (TS_ACCT): 20s watchdog per Session.
    // If the authenticator never calls back (no onResult/onError),
    // log "NO CALLBACK" once and dump the guest pids. Diagnostic
    // only -- it never cancels the session or changes behaviour.
    private static final long WATCHDOG_TIMEOUT_MS = 20000;
    private static final int MESSAGE_COPY_SHARED_ACCOUNT = 4;

    private final BPackageManagerService mPms;
    private final Map<Integer, BUserAccounts> mUserAccountsMap = new HashMap<>();
    private final AuthenticatorCache mAuthenticatorCache = new AuthenticatorCache();

    private final LinkedList<TokenCache> mTokenCaches = new LinkedList<>();
    private final LinkedHashMap<String, Session> mSessions = new LinkedHashMap<String, Session>();
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private final Context mContext;

    public static BAccountManagerService get() {
        return sService;
    }

    public BAccountManagerService() {
        mContext = BlackBoxCore.getContext();
        mPms = BPackageManagerService.get();
    }

    @Override
    public void systemReady() {
        loadAccounts();
        loadAuthenticatorCache(null);
        mPms.addPackageMonitor(this);
    }

    @Override
    public void onPackageUninstalled(String packageName, boolean isRemove, int userId) {
        loadAuthenticatorCache(null);
    }

    /**
     * TwinSpace, 2026-11-27: surface a sign-in failure to the user
     * instead of failing silently (the Play Store just sits on its
     * "Sign in" screen otherwise). One short Toast on the main thread;
     * only ever called for the Google account type, so other accounts
     * are never interrupted. Never throws.
     */
    private void showSignInError(final String msg) {
        try {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Toast.makeText(mContext, msg, Toast.LENGTH_LONG).show();
                    } catch (Throwable t) {
                        Log.e(TAG, "showSignInError failed: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "showSignInError post failed: " + t);
        }
    }

    @Override
    public void onPackageInstalled(String packageName, int userId) {
        loadAuthenticatorCache(packageName);
    }

    private void loadAccounts() {
        Parcel parcel = Parcel.obtain();
        InputStream is = null;
        try {
            File userInfoConf = BEnvironment.getAccountsConf();
            if (!userInfoConf.exists()) {
                return;
            }
            is = new FileInputStream(BEnvironment.getAccountsConf());
            byte[] bytes = FileUtils.toByteArray(is);
            parcel.unmarshall(bytes, 0, bytes.length);
            parcel.setDataPosition(0);

            HashMap<Integer, BUserAccounts> accountsMap = parcel.readHashMap(BUserAccounts.class.getClassLoader());
            if (accountsMap == null)
                return;
            synchronized (mUserAccountsMap) {
                mUserAccountsMap.clear();
                for (Integer key : accountsMap.keySet()) {
                    mUserAccountsMap.put(key, accountsMap.get(key));
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            parcel.recycle();
            CloseUtils.close(is);
        }
    }

    private void saveAllAccounts() {
        synchronized (mUserAccountsMap) {
            Parcel parcel = Parcel.obtain();
            AtomicFile atomicFile = new AtomicFile(BEnvironment.getAccountsConf());
            FileOutputStream fileOutputStream = null;
            try {
                parcel.writeMap(mUserAccountsMap);
                try {
                    fileOutputStream = atomicFile.startWrite();
                    FileUtils.writeParcelToOutput(parcel, fileOutputStream);
                    atomicFile.finishWrite(fileOutputStream);
                } catch (IOException e) {
                    e.printStackTrace();
                    atomicFile.failWrite(fileOutputStream);
                } finally {
                    CloseUtils.close(fileOutputStream);
                }
            } finally {
                parcel.recycle();
            }
        }
    }

    @Override
    public String getPassword(Account account, int userId) throws RemoteException {
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            Log.v(TAG, "getPassword: " + account
                    + ", caller's uid " + Binder.getCallingUid()
                    + ", pid " + Binder.getCallingPid());
        }
        if (account == null) throw new IllegalArgumentException("account is null");
        BUserAccounts accounts = getUserAccounts(userId);
        return readPasswordInternal(accounts, account);
    }

    @Override
    public String getUserData(Account account, String key, int userId) throws RemoteException {
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            String msg = String.format("getUserData( account: %s, key: %s, callerUid: %s, pid: %s",
                    account, key, Binder.getCallingUid(), Binder.getCallingPid());
            Log.v(TAG, msg);
        }
        Objects.requireNonNull(account, "account cannot be null");
        Objects.requireNonNull(key, "key cannot be null");
        BUserAccounts accounts = getUserAccounts(userId);
        return readUserDataInternal(accounts, account, key);
    }

    @Override
    public AuthenticatorDescription[] getAuthenticatorTypes(int userId) throws RemoteException {
        // TwinSpace, 2026-11-27: return ALL registered authenticators
        // (e.g. com.google from in-VA GMS), not only the types that
        // already have an account. The old code iterated the user's
        // existing accounts, so before any Google account was added
        // apps saw no Google authenticator at all and never offered
        // Google sign-in. AOSP returns every registered authenticator;
        // the virtual cache (loaded from the virtual PM) is the source
        // of truth. Accounts themselves stay per-user (per-space) in
        // accounts.conf, so this changes discovery only, not storage.
        List<AuthenticatorDescription> authenticatorDescriptions = new ArrayList<>();
        synchronized (mAuthenticatorCache.authenticators) {
            for (AuthenticatorInfo authenticatorInfo : mAuthenticatorCache.authenticators.values()) {
                authenticatorDescriptions.add(authenticatorInfo.desc);
            }
        }
        return authenticatorDescriptions.toArray(new AuthenticatorDescription[]{});
    }

    @Override
    public Account[] getAccountsForPackage(String packageName, int uid, int userId) throws RemoteException {
        
        BUserAccounts userAccounts = getUserAccounts(userId);
        List<Account> accounts = new ArrayList<>();
        synchronized (userAccounts.lock) {
            for (BAccount account : userAccounts.accounts) {
                Integer visibility = account.visibility.get(packageName);
                if (visibility != null && visibility == AccountManager.VISIBILITY_VISIBLE) {
                    accounts.add(account.account);
                }
            }
        }
        return accounts.toArray(new Account[]{});
    }

    @Override
    public Account[] getAccountsByTypeForPackage(String type, String packageName, int userId) throws RemoteException {
        
        BUserAccounts userAccounts = getUserAccounts(userId);
        List<Account> accounts = new ArrayList<>();
        synchronized (userAccounts.lock) {
            for (BAccount account : userAccounts.accounts) {
                if (account.account.type.equals(type)) {
                    Integer visibility = account.visibility.get(packageName);
                    if (visibility != null && visibility == AccountManager.VISIBILITY_VISIBLE) {
                        accounts.add(account.account);
                    }
                }
            }
        }
        return accounts.toArray(new Account[]{});
    }

    @Override
    public Account[] getAccountsAsUser(String accountType, int userId) throws RemoteException {
        BUserAccounts userAccounts = getUserAccounts(userId);
        List<Account> accounts = new ArrayList<>();
        synchronized (userAccounts.lock) {
            for (BAccount account : userAccounts.accounts) {
                if (account.account.type.equals(accountType)) {
                    accounts.add(account.account);
                }
            }
        }
        return accounts.toArray(new Account[]{});
    }

    @Override
    public void getAccountByTypeAndFeatures(IAccountManagerResponse response, String accountType, String[] features, int userId) throws RemoteException {
        if (response == null) throw new IllegalArgumentException("response is null");
        if (accountType == null) throw new IllegalArgumentException("accountType is null");

        String opPackageName = getCallingPackageName();

        BUserAccounts userAccounts = getUserAccounts(userId);
        if (ArrayUtils.isEmpty(features)) {
            Account[] accountsWithManagedNotVisible = getAccountsFromCache(
                    userAccounts, accountType, opPackageName,
                    true );
            handleGetAccountsResult(
                    response, accountsWithManagedNotVisible, opPackageName, userId);
            return;
        }

        IAccountManagerResponse retrieveAccountsResponse =
                new IAccountManagerResponse.Stub() {
                    @Override
                    public void onResult(Bundle value) throws RemoteException {
                        Parcelable[] parcelables = value.getParcelableArray(
                                AccountManager.KEY_ACCOUNTS);
                        Account[] accounts = new Account[parcelables.length];
                        for (int i = 0; i < parcelables.length; i++) {
                            accounts[i] = (Account) parcelables[i];
                        }
                        handleGetAccountsResult(
                                response, accounts, opPackageName, userId);
                    }

                    @Override
                    public void onError(int errorCode, String errorMessage)
                            throws RemoteException {
                        
                    }
                };
        new GetAccountsByTypeAndFeatureSession(
                userAccounts,
                retrieveAccountsResponse,
                accountType,
                features,
                userId,
                opPackageName,
                true ).bind();
    }

    @Override
    public void getAccountsByFeatures(IAccountManagerResponse response, String type, String[] features, int userId) throws RemoteException {
        if (response == null) throw new IllegalArgumentException("response is null");
        if (type == null) throw new IllegalArgumentException("accountType is null");

        String opPackageName = getCallingPackageName();
        
        BUserAccounts userAccounts = getUserAccounts(userId);
        if (features == null || features.length == 0) {
            Account[] accounts = getAccountsFromCache(userAccounts, type,
                    opPackageName, false);
            Bundle result = new Bundle();
            result.putParcelableArray(AccountManager.KEY_ACCOUNTS, accounts);
            onResult(response, result);
            return;
        }
        new GetAccountsByTypeAndFeatureSession(
                userAccounts,
                response,
                type,
                features,
                userId,
                opPackageName,
                false ).bind();
    }

    @Override
    public boolean addAccountExplicitly(Account account, String password, Bundle extras, int userId) throws RemoteException {
        return addAccountExplicitlyWithVisibility(account, password, extras, null, userId);
    }

    @Override
    public void removeAccountAsUser(IAccountManagerResponse response, Account account, boolean expectActivityLaunch, int userId) throws RemoteException {
        Preconditions.checkArgument(account != null, "account cannot be null");
        Preconditions.checkArgument(response != null, "response cannot be null");
        
        
        BUserAccounts accounts = getUserAccounts(userId);
        new RemoveAccountSession(accounts, response, account, expectActivityLaunch).bind();
    }

    @Override
    public boolean removeAccountExplicitly(Account account, int userId) throws RemoteException {
        final int callingUid = Binder.getCallingUid();
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            Log.v(TAG, "removeAccountExplicitly: " + account
                    + ", caller's uid " + callingUid
                    + ", pid " + Binder.getCallingPid());
        }
        if (account == null) {
            
            Log.e(TAG, "account is null");
            return false;
        }
        BUserAccounts accounts = getUserAccounts(userId);
        return removeAccountInternal(accounts, account);
    }

    @Override
    public void copyAccountToUser(IAccountManagerResponse response, Account account, int userFrom, int userTo) throws RemoteException {
        final BUserAccounts fromAccounts = getUserAccounts(userFrom);
        final BUserAccounts toAccounts = getUserAccounts(userTo);
        if (fromAccounts == null || toAccounts == null) {
            if (response != null) {
                Bundle result = new Bundle();
                result.putBoolean(AccountManager.KEY_BOOLEAN_RESULT, false);
                try {
                    response.onResult(result);
                } catch (RemoteException e) {
                    Slog.w(TAG, "Failed to report error back to the client." + e);
                }
            }
            return;
        }

        Slog.d(TAG, "Copying account " + account.toString()
                + " from user " + userFrom + " to user " + userTo);
        new Session(fromAccounts, response, account.type, false,
                false , account.name,
                false ) {
            @Override
            protected String toDebugString(long now) {
                return super.toDebugString(now) + ", getAccountCredentialsForClone"
                        + ", " + account.type;
            }

            @Override
            public void run() throws RemoteException {
                mAuthenticator.getAccountCredentialsForCloning(this, account);
            }

            @Override
            public void onResult(Bundle result) {
                if (result != null
                        && result.getBoolean(AccountManager.KEY_BOOLEAN_RESULT, false)) {
                    
                    completeCloningAccount(response, result, account, toAccounts, userFrom);
                } else {
                    super.onResult(result);
                }
            }
        }.bind();
    }

    @Override
    public void invalidateAuthToken(String accountType, String authToken, int userId) throws RemoteException {
        BUserAccounts accounts = getUserAccounts(userId);
        synchronized (accounts.lock) {
            boolean changed = false;
            for (BAccount account : accounts.accounts) {
                if (account.account.type.equals(accountType)) {
                    account.accountUserData.values().remove(authToken);
                    changed = true;
                }
            }
            if (changed) {
                saveAllAccounts();
            }
        }

        synchronized (mTokenCaches) {
            Iterator<TokenCache> iterator = mTokenCaches.iterator();
            while (iterator.hasNext()) {
                TokenCache next = iterator.next();
                if (next.account.type.equals(accountType) && next.userId == userId && next.authToken.equals(authToken)) {
                    iterator.remove();
                }
            }
        }
    }

    @Override
    public String peekAuthToken(Account account, String authTokenType, int userId) throws RemoteException {
        Objects.requireNonNull(account, "account cannot be null");
        Objects.requireNonNull(authTokenType, "authTokenType cannot be null");
        BUserAccounts accounts = getUserAccounts(userId);
        if (accounts == null)
            return null;
        synchronized (accounts.lock) {
            return accounts.getAuthToken(account).get(authTokenType);
        }
    }

    @Override
    public void setAuthToken(Account account, String authTokenType, String authToken, int userId) throws RemoteException {
        Objects.requireNonNull(account, "account cannot be null");
        Objects.requireNonNull(authTokenType, "authTokenType cannot be null");

        BUserAccounts accounts = getUserAccounts(userId);
        if (accounts == null)
            return;
        synchronized (accounts.lock) {
            accounts.getAuthToken(account).put(authTokenType, authToken);
            saveAllAccounts();
        }
    }

    @Override
    public void setPassword(Account account, String password, int userId) throws RemoteException {
        Objects.requireNonNull(account, "account cannot be null");
        BUserAccounts accounts = getUserAccounts(userId);
        if (accounts == null)
            return;
        synchronized (accounts.lock) {
            BAccount bAccount = accounts.getAccount(account);
            bAccount.password = password;
            bAccount.authTokens.clear();
            saveAllAccounts();
        }
        synchronized (mTokenCaches) {
            Iterator<TokenCache> iterator = mTokenCaches.iterator();
            while (iterator.hasNext()) {
                TokenCache next = iterator.next();
                if (next.account.equals(account) && next.userId == userId) {
                    iterator.remove();
                }
            }
        }
    }

    @Override
    public void clearPassword(Account account, int userId) throws RemoteException {
        setPassword(account, null, userId);
    }

    @Override
    public void setUserData(Account account, String key, String value, int userId) throws RemoteException {
        if (key == null) throw new IllegalArgumentException("key is null");
        if (account == null) throw new IllegalArgumentException("account is null");

        BUserAccounts accounts = getUserAccounts(userId);
        if (accounts == null)
            return;
        synchronized (accounts.lock) {
            accounts.getAccountUserData(account).put(key, value);
            saveAllAccounts();
        }
    }

    @Override
    public void updateAppPermission(Account account, String authTokenType, int uid, boolean value) throws RemoteException {
        
    }

    @Override
    public void getAuthToken(IAccountManagerResponse response, Account account, String authTokenType, boolean notifyOnAuthFailure, boolean expectActivityLaunch, Bundle loginOptions, int userId) throws RemoteException {
        Preconditions.checkArgument(response != null, "response cannot be null");
        try {
            if (account == null) {
                Slog.w(TAG, "getAuthToken called with null account");
                response.onError(AccountManager.ERROR_CODE_BAD_ARGUMENTS, "account is null");
                return;
            }
            if (authTokenType == null) {
                Slog.w(TAG, "getAuthToken called with null authTokenType");
                response.onError(AccountManager.ERROR_CODE_BAD_ARGUMENTS, "authTokenType is null");
                return;
            }
        } catch (RemoteException e) {
            Slog.w(TAG, "Failed to report error back to the client." + e);
            return;
        }
        final BUserAccounts accounts = getUserAccounts(userId);
        AuthenticatorInfo authenticatorInfo = mAuthenticatorCache.authenticators.get(account.type);

        final boolean customTokens =
                authenticatorInfo != null && authenticatorInfo.desc.customTokens;

        
        final String callerPkg = loginOptions.getString(AccountManager.KEY_ANDROID_PACKAGE_NAME);

        
        loginOptions.putInt(AccountManager.KEY_CALLER_UID, Binder.getCallingUid());
        loginOptions.putInt(AccountManager.KEY_CALLER_PID, Binder.getCallingPid());

        if (notifyOnAuthFailure) {
            loginOptions.putBoolean(AccountManagerCompat.KEY_NOTIFY_ON_FAILURE, true);
        }

        
        
        if (!customTokens) {
            String authToken = readAuthTokenInternal(accounts, account, authTokenType);
            if (authToken != null) {
                Bundle result = new Bundle();
                result.putString(AccountManager.KEY_AUTHTOKEN, authToken);
                result.putString(AccountManager.KEY_ACCOUNT_NAME, account.name);
                result.putString(AccountManager.KEY_ACCOUNT_TYPE, account.type);
                onResult(response, result);
                return;
            }
        }

        if (customTokens) {
            
            String token = readCachedTokenInternal(
                    accounts,
                    account,
                    authTokenType,
                    callerPkg);
            if (token != null) {
                if (Log.isLoggable(TAG, Log.VERBOSE)) {
                    Log.v(TAG, "getAuthToken: cache hit ofr custom token authenticator.");
                }
                Bundle result = new Bundle();
                result.putString(AccountManager.KEY_AUTHTOKEN, token);
                result.putString(AccountManager.KEY_ACCOUNT_NAME, account.name);
                result.putString(AccountManager.KEY_ACCOUNT_TYPE, account.type);
                onResult(response, result);
                return;
            }
        }

        new Session(
                accounts,
                response,
                account.type,
                expectActivityLaunch,
                false ,
                account.name,
                false ) {
            @Override
            protected String toDebugString(long now) {
                if (loginOptions != null) loginOptions.keySet();
                return super.toDebugString(now) + ", getAuthToken"
                        + ", " + account.toString()
                        + ", authTokenType " + authTokenType
                        + ", loginOptions " + loginOptions
                        + ", notifyOnAuthFailure " + notifyOnAuthFailure;
            }

            @Override
            public void run() throws RemoteException {
                
                
                mAuthenticator.getAuthToken(this, account, authTokenType, loginOptions);
            }

            @Override
            public void onResult(Bundle result) {
                if (result != null) {
                    String authToken = result.getString(AccountManager.KEY_AUTHTOKEN);
                    if (authToken != null) {
                        String name = result.getString(AccountManager.KEY_ACCOUNT_NAME);
                        String type = result.getString(AccountManager.KEY_ACCOUNT_TYPE);
                        if (TextUtils.isEmpty(type) || TextUtils.isEmpty(name)) {
                            onError(AccountManager.ERROR_CODE_INVALID_RESPONSE,
                                    "the type and name should not be empty");
                            return;
                        }
                        Account resultAccount = new Account(name, type);
                        if (!customTokens) {
                            saveAuthTokenToDatabase(
                                    mAccounts,
                                    resultAccount,
                                    authTokenType,
                                    authToken);
                        }
                        long expiryMillis = result.getLong(
                                AbstractAccountAuthenticator.KEY_CUSTOM_TOKEN_EXPIRY, 0L);
                        if (customTokens
                                && expiryMillis > System.currentTimeMillis()) {
                            saveCachedToken(
                                    mAccounts,
                                    account,
                                    callerPkg,
                                    authTokenType,
                                    authToken,
                                    expiryMillis);
                        }
                    }

                    Intent intent = result.getParcelable(AccountManager.KEY_INTENT);
                    if (intent != null && notifyOnAuthFailure && !customTokens) {





                    }
                }
                super.onResult(result);
            }
        }.bind();
    }

    // TwinSpace, 2026-11-29 (TS_ACCT): run the GMS sign-in
    // diagnostics once per process (they don't change between
    // addAccount retries).
    private static boolean sGmsDiagnosticsLogged = false;

    /**
     * TwinSpace, 2026-11-29 (TS_ACCT): diagnostic only, runs once
     * per process when addAccount for com.google is first called.
     * Logs the GMS activities that could show the sign-in UI
     * (class name contains AddAccount / MinuteMaid / Login) with
     * their exported flags, and whether the Gservices provider
     * resolves and returns an android_id. Only the PRESENCE of an
     * android_id is logged, never the value. No behaviour change.
     */
    private void logGmsSignInDiagnostics(int userId) {
        if (sGmsDiagnosticsLogged) return;
        sGmsDiagnosticsLogged = true;
        try {
            PackageInfo pi = mPms.getPackageInfo("com.google.android.gms", PackageManager.GET_ACTIVITIES, userId);
            if (pi == null || pi.activities == null) {
                Log.e(TS_ACCT, "GMS activities lookup returned null (no PackageInfo/activities)");
            } else {
                boolean found = false;
                for (android.content.pm.ActivityInfo ai : pi.activities) {
                    if (ai == null || ai.name == null) continue;
                    if (ai.name.contains("AddAccount") || ai.name.contains("MinuteMaid") || ai.name.contains("Login")) {
                        found = true;
                        Log.d(TS_ACCT, "GMS activity class=" + ai.name + " exported=" + ai.exported);
                    }
                }
                if (!found) {
                    Log.e(TS_ACCT, "GMS activities: no AddAccount/MinuteMaid/Login activity found");
                }
            }
        } catch (Exception e) {
            Log.e(TS_ACCT, "GMS activities lookup FAILED " + e);
        }
        // Gservices: does content://com.google.android.gsf.gservices
        // resolve and return an android_id? Log presence only.
        boolean present = false;
        try {
            Uri uri = Uri.withAppendedPath(Uri.parse("content://com.google.android.gsf.gservices"), "android_id");
            Cursor cursor = mContext.getContentResolver().query(uri, null, null, null, null);
            if (cursor != null) {
                try {
                    present = cursor.moveToFirst() && cursor.getString(0) != null;
                } finally {
                    cursor.close();
                }
            }
        } catch (Exception e) {
            Log.e(TS_ACCT, "GMS gservices query FAILED " + e);
        }
        Log.d(TS_ACCT, "GMS gservices android_id present=" + present);
    }

    @Override
    public void addAccount(IAccountManagerResponse response, String accountType, String authTokenType, String[] requiredFeatures, boolean expectActivityLaunch, Bundle optionsIn, int userId) throws RemoteException {
        Log.d(TS_ACCT, "addAccount type=" + accountType + " user=" + userId + " expectLaunch=" + expectActivityLaunch);
        if ("com.google".equals(accountType)) {
            // TwinSpace, 2026-11-29 (TS_ACCT): who is asking for a
            // Google account, and with what? The caller is a guest
            // (Play Store); the binder UID is the shared host UID,
            // so resolve the package via the virtual PM (it falls
            // back to the calling pid's process record).
            int callingUid = Binder.getCallingUid();
            int callingPid = Binder.getCallingPid();
            String callingPackages = "unknown";
            try {
                String[] pkgs = mPms.getPackagesForUid(callingUid, userId);
                callingPackages = Arrays.toString(pkgs);
            } catch (Exception e) {
                callingPackages = "lookup FAILED " + e;
            }
            Log.d(TS_ACCT, "addAccount caller type=" + accountType
                    + " uid=" + callingUid
                    + " pid=" + callingPid
                    + " buid=" + BlackBoxCore.getCallingBUid()
                    + " packages=" + callingPackages
                    + " requiredFeatures=" + Arrays.toString(requiredFeatures)
                    + " optionsNull=" + (optionsIn == null)
                    + " optionsKeys=" + ((optionsIn == null) ? "null" : optionsIn.keySet()));
            logGmsSignInDiagnostics(userId);
        }
        if (response == null) throw new IllegalArgumentException("response is null");
        if (accountType == null) throw new IllegalArgumentException("accountType is null");



        final Bundle options = (optionsIn == null) ? new Bundle() : optionsIn;



        BUserAccounts accounts = getUserAccounts(userId);
        new Session(accounts, response, accountType, expectActivityLaunch,
                true , null ,
                false , true ) {
            @Override
            public void run() throws RemoteException {
                Log.d(TS_ACCT, "IAccountAuthenticator.addAccount type=" + mAccountType);
                mAuthenticator.addAccount(this, mAccountType, authTokenType, requiredFeatures,
                        options);
                // TwinSpace, 2026-11-29 (TS_ACCT): the binder call
                // above is synchronous -- if this line never appears,
                // the GMS authenticator is hanging INSIDE addAccount.
                // If it appears but onResult/onError never fire, the
                // authenticator returned without calling back.
                Log.d(TS_ACCT, "IAccountAuthenticator.addAccount RETURNED type=" + mAccountType);
            }

            @Override
            protected String toDebugString(long now) {
                return super.toDebugString(now) + ", addAccount"
                        + ", accountType " + accountType
                        + ", requiredFeatures " + Arrays.toString(requiredFeatures);
            }
        }.bind();
    }

    @Override
    public void addAccountAsUser(IAccountManagerResponse response, String accountType, String authTokenType, String[] requiredFeatures, boolean expectActivityLaunch, Bundle options, int userId) throws RemoteException {
        // TwinSpace, 2026-11-27: this was an empty no-op -- any caller
        // (e.g. the Play Store's add-account flow) got total silence:
        // no error, no sign-in UI, no account. Delegate to addAccount,
        // which binds the in-VA authenticator for the type.
        addAccount(response, accountType, authTokenType, requiredFeatures, expectActivityLaunch, options, userId);
    }

    @Override
    public void updateCredentials(IAccountManagerResponse response, Account account, String authTokenType, boolean expectActivityLaunch, Bundle loginOptions, int userId) throws RemoteException {
        if (response == null) throw new IllegalArgumentException("response is null");
        if (account == null) throw new IllegalArgumentException("account is null");
        long identityToken = clearCallingIdentity();
        BUserAccounts accounts = getUserAccounts(userId);
        new Session(accounts, response, account.type, expectActivityLaunch,
                true , account.name,
                false , true ) {
            @Override
            public void run() throws RemoteException {
                mAuthenticator.updateCredentials(this, account, authTokenType, loginOptions);
            }
            @Override
            protected String toDebugString(long now) {
                if (loginOptions != null) loginOptions.keySet();
                return super.toDebugString(now) + ", updateCredentials"
                        + ", " + account.toString()
                        + ", authTokenType " + authTokenType
                        + ", loginOptions " + loginOptions;
            }
        }.bind();
    }

    @Override
    public void editProperties(IAccountManagerResponse response, String accountType, boolean expectActivityLaunch, int userId) throws RemoteException {
        if (response == null) throw new IllegalArgumentException("response is null");
        if (accountType == null) throw new IllegalArgumentException("accountType is null");

        BUserAccounts accounts = getUserAccounts(userId);
        new Session(accounts, response, accountType, expectActivityLaunch,
                true , null ,
                false ) {
            @Override
            public void run() throws RemoteException {
                mAuthenticator.editProperties(this, mAccountType);
            }
            @Override
            protected String toDebugString(long now) {
                return super.toDebugString(now) + ", editProperties"
                        + ", accountType " + accountType;
            }
        }.bind();
    }

    @Override
    public void confirmCredentialsAsUser(IAccountManagerResponse response, Account account, Bundle options, boolean expectActivityLaunch, int userId) throws RemoteException {
        // TwinSpace, 2026-11-27: this was an empty body -- any caller
        // got total silence (no error, no UI, no result). Implemented
        // the same way as updateCredentials: a Session that calls
        // IAccountAuthenticator.confirmCredentials. (updateCredentials
        // also calls clearCallingIdentity() first; that is NOT mirrored
        // here -- it is never restored in updateCredentials, and
        // addAccount, the closest analog, does not use it.)
        if (response == null) throw new IllegalArgumentException("response is null");
        if (account == null) throw new IllegalArgumentException("account is null");
        BUserAccounts accounts = getUserAccounts(userId);
        new Session(accounts, response, account.type, expectActivityLaunch,
                true, account.name,
                false, true) {
            @Override
            public void run() throws RemoteException {
                mAuthenticator.confirmCredentials(this, account, options);
            }
            @Override
            protected String toDebugString(long now) {
                return super.toDebugString(now) + ", confirmCredentials"
                        + ", " + account.toString()
                        + ", options " + options;
            }
        }.bind();
    }

    @Override
    public boolean accountAuthenticated(Account account, int userId) throws RemoteException {
        Objects.requireNonNull(account, "account cannot be null");
        BUserAccounts userAccounts = getUserAccounts(userId);
        if (userAccounts == null)
            return false;
        return updateLastAuthenticatedTime(userAccounts, account);
    }

    @Override
    public void getAuthTokenLabel(IAccountManagerResponse response, String accountType, String authTokenType, int userId) throws RemoteException {
        Preconditions.checkArgument(accountType != null, "accountType cannot be null");
        Preconditions.checkArgument(authTokenType != null, "authTokenType cannot be null");



        BUserAccounts accounts = getUserAccounts(userId);
        new Session(accounts, response, accountType, false ,
                false ,  null ,
                false ) {
            @Override
            protected String toDebugString(long now) {
                return super.toDebugString(now) + ", getAuthTokenLabel"
                        + ", " + accountType
                        + ", authTokenType " + authTokenType;
            }

            @Override
            public void run() throws RemoteException {
                mAuthenticator.getAuthTokenLabel(this, authTokenType);
            }

            @Override
            public void onResult(Bundle result) {
                if (result != null) {
                    String label = result.getString(AccountManager.KEY_AUTH_TOKEN_LABEL);
                    Bundle bundle = new Bundle();
                    bundle.putString(AccountManager.KEY_AUTH_TOKEN_LABEL, label);
                    super.onResult(bundle);
                } else {
                    super.onResult(result);
                }
            }
        }.bind();
    }

    @Override
    public Map getPackagesAndVisibilityForAccount(Account account, int userId) throws RemoteException {
        return new HashMap<>();
    }

    protected void saveCachedToken(BUserAccounts accounts,
                                   Account account,
                                   String callerPkg,
                                   String tokenType,
                                   String token,
                                   long expiryMillis) {
        if (account == null || tokenType == null || callerPkg == null) {
            return;
        }
        TokenCache cache = new TokenCache(accounts.userId, account, callerPkg, tokenType, token, expiryMillis);
        synchronized (mTokenCaches) {
            mTokenCaches.add(cache);
        }
    }

    protected void saveAuthTokenToDatabase(BUserAccounts accounts, Account account, String
                                           authTokenType, String authToken) {
        if (accounts == null)
            return;
        synchronized (accounts.lock) {
            accounts.getAuthToken(account).put(authTokenType, authToken);
            saveAllAccounts();
        }
    }

    protected String readCachedTokenInternal(
            BUserAccounts accounts,
            Account account,
            String tokenType,
            String callingPackage) {
        long nowTime = System.currentTimeMillis();
        synchronized (mTokenCaches) {
            Iterator<TokenCache> iterator = mTokenCaches.iterator();
            while (iterator.hasNext()) {
                TokenCache next = iterator.next();

                if (next.userId == accounts.userId && next.account.equals(account) && next.authTokenType.equals(tokenType) && next.packageName.equals(callingPackage)) {
                    if (next.expiryEpochMillis > nowTime) {
                        return next.authToken;
                    } else {
                        iterator.remove();
                    }
                }
            }
            return null;
        }
    }

    protected String readAuthTokenInternal(BUserAccounts accounts, Account account,
                                           String authTokenType) {
        if (accounts == null)
            return null;
        
        synchronized (accounts.lock) {
            Map<String, String> authToken = accounts.getAuthToken(account);
            return authToken.get(authTokenType);
        }
    }

    private void completeCloningAccount(IAccountManagerResponse response,
                                        final Bundle accountCredentials, final Account account, final BUserAccounts targetUser,
                                        final int parentUserId){
        new Session(targetUser, response, account.type, false,
                false , account.name,
                false ) {
            @Override
            protected String toDebugString(long now) {
                return super.toDebugString(now) + ", getAccountCredentialsForClone"
                        + ", " + account.type;
            }

            @Override
            public void run() throws RemoteException {
                
                for (Account acc : getAccounts(parentUserId, mContext.getPackageName())) {
                    if (acc.equals(account)) {
                        mAuthenticator.addAccountFromCredentials(
                                this, account, accountCredentials);
                        break;
                    }
                }
            }

            @Override
            public void onResult(Bundle result) {
                
                
                
                

                super.onResult(result);
            }

            @Override
            public void onError(int errorCode, String errorMessage) {
                super.onError(errorCode,  errorMessage);
                
                
            }

        }.bind();

    }

    public Account[] getAccounts(int userId, String opPackageName) {
        BUserAccounts userAccounts = getUserAccounts(userId);
        return userAccounts.accounts.toArray(new Account[]{});
    }

    @Override
    public boolean addAccountExplicitlyWithVisibility(Account account, String password,
                                                      Bundle extras, Map packageToVisibility, int userId) {
        
        
        BUserAccounts accounts = getUserAccounts(userId);
        return addAccountInternal(accounts, account, password, extras,
                (Map<String, Integer>) packageToVisibility);
    }

    @Override
    public boolean setAccountVisibility(Account account, String packageName, int newVisibility, int userId) throws RemoteException {
        Objects.requireNonNull(account, "account cannot be null");
        Objects.requireNonNull(packageName, "packageName cannot be null");
        BUserAccounts userAccounts = getUserAccounts(userId);
        if (userAccounts == null)
            return false;
        return setAccountVisibility(account, packageName, newVisibility, userAccounts);
    }

    @Override
    public int getAccountVisibility(Account account, String packageName, int userId) throws RemoteException {
        Objects.requireNonNull(account, "account cannot be null");
        Objects.requireNonNull(packageName, "packageName cannot be null");
        BUserAccounts accounts = getUserAccounts(userId);
        if (AccountManager.PACKAGE_NAME_KEY_LEGACY_VISIBLE.equals(packageName)) {
            int visibility = getAccountVisibilityFromCache(account, packageName, accounts);
            if (AccountManager.VISIBILITY_UNDEFINED != visibility) {
                return visibility;
            } else {
                return AccountManager.VISIBILITY_USER_MANAGED_VISIBLE;
            }
        }
        if (AccountManager.PACKAGE_NAME_KEY_LEGACY_NOT_VISIBLE.equals(packageName)) {
            int visibility = getAccountVisibilityFromCache(account, packageName, accounts);
            if (AccountManager.VISIBILITY_UNDEFINED != visibility) {
                return visibility;
            } else {
                return AccountManager.VISIBILITY_USER_MANAGED_NOT_VISIBLE;
            }
        }
        return resolveAccountVisibility(account, packageName, accounts);
    }

    @Override
    public Map getAccountsAndVisibilityForPackage(String packageName, String accountType, int userId) throws RemoteException {
        Map<Account, Integer> hashMap = new HashMap<>();
        BUserAccounts userAccounts = getUserAccounts(userId);
        synchronized (userAccounts.lock) {
            for (BAccount account : userAccounts.accounts) {
                if (account.account.type.equals(accountType)) {
                    Integer integer = userAccounts.getVisibility(account.account).get(packageName);
                    if (integer != null)
                        hashMap.put(account.account, integer);
                }
            }
        }
        return hashMap;
    }

    @Override
    public void registerAccountListener(String[] accountTypes, String opPackageName, int userId) throws RemoteException {

    }

    @Override
    public void unregisterAccountListener(String[] accountTypes, String opPackageName, int userId) throws RemoteException {

    }

    private boolean addAccountInternal(BUserAccounts accounts, Account account, String password,
                                       Bundle extras, Map<String, Integer> packageToVisibility) {
        if (accounts == null) {
            accounts = new BUserAccounts();
        }
        synchronized (accounts.lock) {
            BAccount bAccount = accounts.getAccount(account);
            if (bAccount != null) {
                Slog.d(TAG, "skipping since insertExtra failed for key " + account);
                return false;
            }
            bAccount = accounts.addAccount(account);
            bAccount.password = password;
            if (extras != null) {
                for (String key : extras.keySet()) {
                    final String value = extras.getString(key);
                    bAccount.insertExtra(key, value);
                }
            }

            if (packageToVisibility != null) {
                for (Map.Entry<String, Integer> entry : packageToVisibility.entrySet()) {
                    setAccountVisibility(account, entry.getKey() ,
                            entry.getValue() ,
                            accounts);
                }
            }
        }
        saveAllAccounts();
        return true;
    }

    private boolean setAccountVisibility(Account account, String packageName, int newVisibility, BUserAccounts accounts) {
        synchronized (accounts.lock) {
            BAccount bAccount = accounts.getAccount(account);
            if (bAccount == null)
                return false;

            bAccount.visibility.put(packageName, newVisibility);
            return true;
        }
    }

    protected Account[] getAccountsFromCache(BUserAccounts userAccounts, String accountType, String callingPackage, boolean includeManagedNotVisible) {
        if (accountType != null) {
            Account[] accounts;
            synchronized (userAccounts.lock) {
                accounts = userAccounts.getAccountsByType(accountType);
            }
            if (accounts == null) {
                return EMPTY_ACCOUNT_ARRAY;
            } else {
                return filterAccounts(userAccounts, Arrays.copyOf(accounts, accounts.length), callingPackage, includeManagedNotVisible);
            }
        } else {
            int totalLength = 0;
            Account[] accountsArray;
            synchronized (mUserAccountsMap) {
                for (BUserAccounts bUserAccounts : mUserAccountsMap.values()) {
                    totalLength += bUserAccounts.toAccounts().length;
                }

                if (totalLength == 0) {
                    return EMPTY_ACCOUNT_ARRAY;
                }
                accountsArray = new Account[totalLength];
                totalLength = 0;
                for (BUserAccounts bUserAccounts : mUserAccountsMap.values()) {
                    Account[] accountsOfType = bUserAccounts.toAccounts();
                    System.arraycopy(accountsOfType, 0, accountsArray, totalLength,
                            accountsOfType.length);
                    totalLength += accountsOfType.length;
                }
            }
            return filterAccounts(userAccounts, accountsArray, callingPackage,
                    includeManagedNotVisible);
        }
    }

    @NonNull
    private Account[] filterAccounts(BUserAccounts accounts, Account[] unfiltered, String callingPackage, boolean includeManagedNotVisible) {
        Map<Account, Integer> firstPass = new LinkedHashMap<>();
        for (Account account : unfiltered) {
            int visibility = resolveAccountVisibility(account, callingPackage, accounts);
            if ((visibility == AccountManager.VISIBILITY_VISIBLE
                    || visibility == AccountManager.VISIBILITY_USER_MANAGED_VISIBLE)
                    || (includeManagedNotVisible
                    && (visibility
                    == AccountManager.VISIBILITY_USER_MANAGED_NOT_VISIBLE))) {
                firstPass.put(account, visibility);
            }
        }





        return firstPass.keySet().toArray(new Account[]{});
    }

    
    private Integer resolveAccountVisibility(Account account, @NonNull String packageName,
                                             BUserAccounts accounts) {
        if (accounts == null) {
            return AccountManager.VISIBILITY_NOT_VISIBLE;
        }
        BAccount bAccount = accounts.getAccount(account);
        if (bAccount == null) {
            return AccountManager.VISIBILITY_NOT_VISIBLE;
        }

        
        int visibility = getAccountVisibilityFromCache(account, packageName, accounts);
        if (AccountManager.VISIBILITY_UNDEFINED != visibility) {
            return visibility;
        }
        return AccountManager.VISIBILITY_NOT_VISIBLE;
    }

    
    private int getAccountVisibilityFromCache(Account account, String packageName,
                                              BUserAccounts accounts) {
        synchronized (accounts.lock) {
            Map<String, Integer> accountVisibility =
                    getPackagesAndVisibilityForAccountLocked(account, accounts);
            Integer visibility = accountVisibility.get(packageName);
            return visibility != null ? visibility : AccountManager.VISIBILITY_UNDEFINED;
        }
    }

    private @NonNull
    Map<String, Integer> getPackagesAndVisibilityForAccountLocked(Account account,
                                                                  BUserAccounts accounts) {
        return accounts.getVisibility(account);
    }

    private void handleGetAccountsResult(
            IAccountManagerResponse response,
            Account[] accounts,
            String callingPackage,
            int userId) {

        if (needToStartChooseAccountActivity(accounts, callingPackage, userId)) {

            return;
        }
        if (accounts.length == 1) {
            Bundle bundle = new Bundle();
            bundle.putString(AccountManager.KEY_ACCOUNT_NAME, accounts[0].name);
            bundle.putString(AccountManager.KEY_ACCOUNT_TYPE, accounts[0].type);
            onResult(response, bundle);
            return;
        }
        
        onResult(response, new Bundle());
    }

    private boolean needToStartChooseAccountActivity(Account[] accounts, String callingPackage, int userId) {
        if (accounts.length < 1) return false;
        if (accounts.length > 1) return true;
        Account account = accounts[0];
        BUserAccounts userAccounts = getUserAccounts(userId);
        int visibility = resolveAccountVisibility(account, callingPackage, userAccounts);
        if (visibility == AccountManager.VISIBILITY_USER_MANAGED_NOT_VISIBLE) return true;
        return false;
    }

    private String readUserDataInternal(BUserAccounts accounts, Account account, String key) {
        if (accounts == null)
            return null;
        synchronized (accounts.lock) {
            Map<String, String> accountUserData = accounts.getAccountUserData(account);
            return accountUserData.get(key);
        }
    }

    public String readPasswordInternal(BUserAccounts accounts, Account account) {
        if (accounts == null)
            return null;
        synchronized (accounts.lock) {
            BAccount bAccount = accounts.getAccount(account);
            if (bAccount == null)
                return null;
            return bAccount.password;
        }
    }

    public BUserAccounts getUserAccounts(int userId) {
        synchronized (mUserAccountsMap) {
            BUserAccounts bUserAccounts = mUserAccountsMap.get(userId);
            if (bUserAccounts == null) {
                bUserAccounts = new BUserAccounts();
                mUserAccountsMap.put(userId, bUserAccounts);
            }
            return mUserAccountsMap.get(userId);
        }
    }

    private boolean isAccountPresentForCaller(String accountName, String accountType, int userId) {
        BUserAccounts userAccounts = getUserAccounts(userId);
        if (userAccounts != null) {
            BAccount account = userAccounts.getAccount(new Account(accountName, accountType));
            return account != null;
        }
        return false;
    }

    private boolean removeAccountInternal(BUserAccounts accounts, Account account) {
        synchronized (accounts.lock) {
            boolean del = accounts.delAccount(account);
            if (del) {
                saveAllAccounts();
            }
            return del;
        }
    }

    private class RemoveAccountSession extends Session {
        final Account mAccount;
        public RemoveAccountSession(BUserAccounts accounts, IAccountManagerResponse response,
                                    Account account, boolean expectActivityLaunch) {
            super(accounts, response, account.type, expectActivityLaunch,
                    true , account.name,
                    false );
            mAccount = account;
        }

        @Override
        protected String toDebugString(long now) {
            return super.toDebugString(now) + ", removeAccount"
                    + ", account " + mAccount;
        }

        @Override
        public void run() throws RemoteException {
            mAuthenticator.getAccountRemovalAllowed(this, mAccount);
        }

        @Override
        public void onResult(Bundle result) {
            if (result != null && result.containsKey(AccountManager.KEY_BOOLEAN_RESULT)
                    && !result.containsKey(AccountManager.KEY_INTENT)) {
                final boolean removalAllowed = result.getBoolean(AccountManager.KEY_BOOLEAN_RESULT);
                if (removalAllowed) {
                    removeAccountInternal(mAccounts, mAccount);
                }
                IAccountManagerResponse response = getResponseAndClose();
                if (response != null) {
                    if (Log.isLoggable(TAG, Log.VERBOSE)) {
                        Log.v(TAG, getClass().getSimpleName() + " calling onResult() on response "
                                + response);
                    }
                    try {
                        response.onResult(result);
                    } catch (RemoteException e) {
                        Slog.e(TAG, "Error calling onResult()", e);
                    }
                }
            }
            super.onResult(result);
        }
    }

    private class GetAccountsByTypeAndFeatureSession extends Session {
        private final String[] mFeatures;
        private volatile Account[] mAccountsOfType = null;
        private volatile ArrayList<Account> mAccountsWithFeatures = null;
        private volatile int mCurrentAccount = 0;
        private final int mUserId;
        private final String mPackageName;
        private final boolean mIncludeManagedNotVisible;

        public GetAccountsByTypeAndFeatureSession(
                BUserAccounts accounts,
                IAccountManagerResponse response,
                String type,
                String[] features,
                int userId,
                String packageName,
                boolean includeManagedNotVisible) {
            super(accounts, response, type, false ,
                    true , null ,
                    false );
            mUserId = userId;
            mFeatures = features;
            mPackageName = packageName;
            mIncludeManagedNotVisible = includeManagedNotVisible;
        }

        @Override
        public void run() throws RemoteException {
            mAccountsOfType = getAccountsFromCache(mAccounts, mAccountType, mPackageName, mIncludeManagedNotVisible);
            
            mAccountsWithFeatures = new ArrayList<>(mAccountsOfType.length);
            mCurrentAccount = 0;

            checkAccount();
        }

        public void checkAccount() {
            if (mCurrentAccount >= mAccountsOfType.length) {
                sendResult();
                return;
            }

            final IAccountAuthenticator accountAuthenticator = mAuthenticator;
            if (accountAuthenticator == null) {
                
                
                
                
                if (Log.isLoggable(TAG, Log.VERBOSE)) {
                    Log.v(TAG, "checkAccount: aborting session since we are no longer"
                            + " connected to the authenticator, " + toDebugString());
                }
                return;
            }
            try {
                accountAuthenticator.hasFeatures(this, mAccountsOfType[mCurrentAccount], mFeatures);
            } catch (RemoteException e) {
                onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION, "remote exception");
            }
        }

        @Override
        public void onResult(Bundle result) {
            mNumResults++;
            if (result == null) {
                onError(AccountManager.ERROR_CODE_INVALID_RESPONSE, "null bundle");
                return;
            }
            if (result.getBoolean(AccountManager.KEY_BOOLEAN_RESULT, false)) {
                mAccountsWithFeatures.add(mAccountsOfType[mCurrentAccount]);
            }
            mCurrentAccount++;
            checkAccount();
        }

        public void sendResult() {
            IAccountManagerResponse response = getResponseAndClose();
            if (response != null) {
                try {
                    Account[] accounts = new Account[mAccountsWithFeatures.size()];
                    for (int i = 0; i < accounts.length; i++) {
                        accounts[i] = mAccountsWithFeatures.get(i);
                    }
                    if (Log.isLoggable(TAG, Log.VERBOSE)) {
                        Log.v(TAG, getClass().getSimpleName() + " calling onResult() on response "
                                + response);
                    }
                    Bundle result = new Bundle();
                    result.putParcelableArray(AccountManager.KEY_ACCOUNTS, accounts);
                    response.onResult(result);
                } catch (RemoteException e) {
                    
                    if (Log.isLoggable(TAG, Log.VERBOSE)) {
                        Log.v(TAG, "failure while notifying response", e);
                    }
                }
            }
        }

        @Override
        protected String toDebugString(long now) {
            return super.toDebugString(now) + ", getAccountsByTypeAndFeatures"
                    + ", " + (mFeatures != null ? TextUtils.join(",", mFeatures) : null);
        }
    }

    private static final class AuthenticatorInfo {
        final AuthenticatorDescription desc;
        final ServiceInfo serviceInfo;

        AuthenticatorInfo(AuthenticatorDescription desc, ServiceInfo info) {
            this.desc = desc;
            this.serviceInfo = info;
        }
    }

    private static final class AuthenticatorCache {
        final Map<String, AuthenticatorInfo> authenticators = new HashMap<>();
    }

    private static AuthenticatorDescription parseAuthenticatorDescription(Resources resources, String packageName,
                                                                          AttributeSet attributeSet) {
        RstyleableStatic rstyleableStatic = BRRstyleable.get();
        TypedArray array = resources.obtainAttributes(attributeSet, rstyleableStatic.AccountAuthenticator());
        try {
            String accountType = array.getString(rstyleableStatic.AccountAuthenticator_accountType());
            int label = array.getResourceId(rstyleableStatic.AccountAuthenticator_label(), 0);
            int icon = array.getResourceId(rstyleableStatic.AccountAuthenticator_icon(), 0);
            int smallIcon = array.getResourceId(rstyleableStatic.AccountAuthenticator_smallIcon(), 0);
            int accountPreferences = array.getResourceId(rstyleableStatic.AccountAuthenticator_accountPreferences(), 0);
            boolean customTokens = array.getBoolean(rstyleableStatic.AccountAuthenticator_customTokens(), false);
            if (TextUtils.isEmpty(accountType)) {
                return null;
            }
            return new AuthenticatorDescription(accountType, packageName, label, icon, smallIcon, accountPreferences,
                    customTokens);
        } finally {
            array.recycle();
        }
    }

    /**
     * TwinSpace, 2026-11-27: SERVER PROCESS ONLY. This runs on the
     * :black service instance (systemReady / package monitor). Never
     * call it from the main process -- the service singleton there is
     * empty, so a static wrapper around it always reported an empty
     * cache (the GMS Manager "authenticator not found" false
     * negative). Non-server callers must ask the server over the
     * binder: BAccountManager.get().getAuthenticatorTypes().
     */
    public void loadAuthenticatorCache(String packageName) {
        // TwinSpace, 2026-11-27: only clear the whole cache on a full
        // refresh (packageName == null). On a single-package refresh
        // (a package was just installed), MERGE its authenticators in:
        // the old code cleared everything first, so installing one
        // Google package wiped the authenticators of every other one
        // -- e.g. installing GSF after GMS could drop the com.google
        // authenticator entirely, and addAccount would then fail with
        // "bind failure" and no account could ever be added.
        if (packageName == null) {
            mAuthenticatorCache.authenticators.clear();
        }
        Intent intent = new Intent(AccountManager.ACTION_AUTHENTICATOR_INTENT);
        if (packageName != null) {
            intent.setPackage(packageName);
        }
        // TwinSpace, 2026-11-27 (TS_ACCT trace): record what the
        // intent query actually returns in the SERVER process, so a
        // missing com.google can be traced to the query or to the
        // direct-scan fallback below instead of guessed at.
        List<ResolveInfo> queried = mPms.queryIntentServices(intent,
                PackageManager.GET_META_DATA, BUserHandle.USER_ALL);
        Log.d("TS_ACCT", "loadAuthenticatorCache(" + packageName + "): queryIntentServices(ACTION_AUTHENTICATOR_INTENT) returned "
                + (queried == null ? "null" : queried.size() + " services"));
        generateServicesMap(
                queried,
                mAuthenticatorCache.authenticators, new RegisteredServicesParser());
        // TwinSpace, 2026-11-27: fallback -- the intent query above came
        // back empty on a real device even with GMS installed (the GMS
        // Manager diagnostic showed "Google authenticator পাওয়া যায়নি"),
        // so addAccount could never bind. The virtual PM's intent
        // resolution can miss GMS's authenticator service (e.g. split-APK
        // resources the XML parser cannot read). Scan the installed
        // Google packages' services directly for the authenticator
        // declaration and register it, so addAccount can bind to it.
        // Only fills in types the query missed.
        if (!mAuthenticatorCache.authenticators.containsKey("com.google")) {
            registerGoogleAuthenticator("com.google.android.gms");
            registerGoogleAuthenticator("com.google.android.gsf.login");
            registerGoogleAuthenticator("com.google.android.gsf");
        }
        Log.d(TAG, "loadAuthenticatorCache(" + packageName + "): "
                + mAuthenticatorCache.authenticators.size()
                + " authenticators cached: " + mAuthenticatorCache.authenticators.keySet());
    }

    /**
     * TwinSpace, 2026-11-27: direct-scan fallback for the Google
     * authenticator. The intent query above can come back empty even
     * with GMS installed, so scan one installed Google package's own
     * services directly and register its authenticator, bypassing both
     * the intent query and the XML parse.
     *
     * Two bugs in the first version of this fallback (fixed here):
     * 1. It called getPackageInfo with BUserHandle.USER_ALL (-1), but
     *    BPackageManagerService.getPackageInfo first checks
     *    sUserManager.exists(userId), and exists(-1) is false (only
     *    real users are in the user map) -- so it always returned null
     *    and the fallback silently did nothing. A REAL user id must be
     *    used (see getFirstUserId).
     * 2. It required the service's meta-data to contain the
     *    authenticator key, but the meta-data is exactly what can be
     *    missing/broken for GMS in the virtual PM. So a service is now
     *    also accepted by class name: GMS's authenticator is
     *    GoogleAccountAuthenticatorService, and any service whose class
     *    name contains "Authenticator" in a Google package is the
     *    com.google authenticator. When the XML cannot be read, the
     *    type is registered directly with the real service component --
     *    that is all bindToAuthenticator needs.
     */
    private void registerGoogleAuthenticator(String packageName) {
        int userId = getFirstUserId();
        try {
            PackageInfo pi = mPms.getPackageInfo(packageName,
                    PackageManager.GET_SERVICES, userId);
            // TwinSpace, 2026-11-27 (TS_ACCT trace): record what the
            // direct scan actually sees in the SERVER process for this
            // package, so a missing com.google can be traced to the
            // package info, the service list, or the match itself.
            Log.d("TS_ACCT", "registerGoogleAuthenticator(" + packageName + ", userId=" + userId + "): getPackageInfo(GET_SERVICES) services="
                    + (pi == null ? "null PackageInfo" : (pi.services == null ? "null" : pi.services.length)));
            if (pi != null && pi.services != null) {
                RegisteredServicesParser accountParser = new RegisteredServicesParser();
                for (ServiceInfo si : pi.services) {
                    if (si == null || si.name == null) {
                        continue;
                    }
                    boolean hasMetaData = si.metaData != null
                            && si.metaData.containsKey(AccountManager.AUTHENTICATOR_META_DATA_NAME);
                    boolean looksLikeAuthenticator = si.name.contains("Authenticator");
                    if (!hasMetaData && !looksLikeAuthenticator) {
                        continue;
                    }
                    AuthenticatorDescription desc = null;
                    if (hasMetaData) {
                        try {
                            XmlResourceParser parser = accountParser.getParser(mContext, si,
                                    AccountManager.AUTHENTICATOR_META_DATA_NAME);
                            if (parser != null) {
                                AttributeSet attributeSet = Xml.asAttributeSet(parser);
                                int type;
                                while ((type = parser.next()) != XmlPullParser.END_DOCUMENT
                                        && type != XmlPullParser.START_TAG) {
                                }
                                if (AccountManager.AUTHENTICATOR_ATTRIBUTES_NAME.equals(parser.getName())) {
                                    desc = parseAuthenticatorDescription(
                                            accountParser.getResources(mContext, si.applicationInfo),
                                            si.packageName, attributeSet);
                                }
                            }
                        } catch (Exception e) {
                            e.printStackTrace();
                        }
                    }
                    if (desc == null) {
                        desc = new AuthenticatorDescription("com.google", si.packageName,
                                0, 0, 0, 0, true);
                        Log.w(TAG, "registerGoogleAuthenticator: registering "
                                + si.packageName + "/" + si.name
                                + " as com.google directly (no usable authenticator XML)");
                    }
                    mAuthenticatorCache.authenticators.put(desc.type, new AuthenticatorInfo(desc, si));
                    Log.d("TS_ACCT", "registerGoogleAuthenticator: registered " + desc.type
                            + " from " + si.packageName + "/" + si.name);
                    return;
                }
            }
            Log.d("TS_ACCT", "registerGoogleAuthenticator(" + packageName + "): no authenticator service matched in the service list, trying the explicit component");
            // Last resort: look the known GMS authenticator service up
            // by its explicit component, in case the package's service
            // list itself is empty.
            ServiceInfo si = mPms.getServiceInfo(new ComponentName(packageName,
                    "com.google.android.gms.auth.account.authenticator.GoogleAccountAuthenticatorService"),
                    0, userId);
            if (si != null) {
                AuthenticatorDescription desc = new AuthenticatorDescription("com.google",
                        si.packageName, 0, 0, 0, 0, true);
                mAuthenticatorCache.authenticators.put(desc.type, new AuthenticatorInfo(desc, si));
                Log.d("TS_ACCT", "registerGoogleAuthenticator: registered com.google by explicit component "
                        + si.packageName + "/" + si.name);
            } else {
                Log.w("TS_ACCT", "registerGoogleAuthenticator(" + packageName + "): explicit GoogleAccountAuthenticatorService component NOT found -- com.google will stay missing");
            }
        } catch (Exception e) {
            Log.e("TS_ACCT", "registerGoogleAuthenticator(" + packageName + ") failed", e);
            e.printStackTrace();
        }
    }

    /**
     * TwinSpace, 2026-11-27: the first real virtual user id (>= 0).
     * BUserHandle.USER_ALL (-1) must NOT be used for package lookups:
     * BPackageManagerService.getPackageInfo rejects it because
     * BUserManagerService.exists(-1) is false.
     */
    private int getFirstUserId() {
        try {
            List<BUserInfo> users = BUserManagerService.get().getUsers();
            if (users != null) {
                for (BUserInfo user : users) {
                    if (user != null && user.id >= 0) {
                        return user.id;
                    }
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return 0;
    }

    private void generateServicesMap(List<ResolveInfo> services, Map<String, AuthenticatorInfo> map,
                                     RegisteredServicesParser accountParser) {
        for (ResolveInfo info : services) {
            XmlResourceParser parser = accountParser.getParser(mContext, info.serviceInfo,
                    AccountManager.AUTHENTICATOR_META_DATA_NAME);
            if (parser != null) {
                try {
                    AttributeSet attributeSet = Xml.asAttributeSet(parser);
                    int type;
                    while ((type = parser.next()) != XmlPullParser.END_DOCUMENT && type != XmlPullParser.START_TAG) {
                        
                    }
                    if (AccountManager.AUTHENTICATOR_ATTRIBUTES_NAME.equals(parser.getName())) {
                        AuthenticatorDescription desc = parseAuthenticatorDescription(
                                accountParser.getResources(mContext, info.serviceInfo.applicationInfo),
                                info.serviceInfo.packageName, attributeSet);
                        if (desc != null) {
                            map.put(desc.type, new AuthenticatorInfo(desc, info.serviceInfo));
                        }
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
        }
    }

    private abstract class Session extends IAccountAuthenticatorResponse.Stub
            implements IBinder.DeathRecipient, ServiceConnection {
        IAccountManagerResponse mResponse;
        final String mAccountType;
        final boolean mExpectActivityLaunch;
        final long mCreationTime;
        final String mAccountName;
        
        final boolean mAuthDetailsRequired;
        
        
        
        
        final boolean mUpdateLastAuthenticatedTime;

        public int mNumResults = 0;
        private int mNumRequestContinued = 0;
        private int mNumErrors = 0;

        // TwinSpace, 2026-11-29 (TS_ACCT): 20s watchdog. Set when
        // onResult/onError arrives; the watchdog logs "NO CALLBACK"
        // once and dumps the guest pids if neither ever arrives.
        private boolean mCallbackReceived = false;
        private boolean mWatchdogFired = false;
        private final Runnable mWatchdogRunnable = new Runnable() {
            @Override
            public void run() {
                if (mCallbackReceived || mWatchdogFired) return;
                mWatchdogFired = true;
                long elapsedMs = SystemClock.elapsedRealtime() - mCreationTime;
                Log.e(TS_ACCT, "NO CALLBACK type=" + mAccountType + " elapsedMs=" + elapsedMs);
                // Dump the guest processes' pids so the log shows
                // whether the authenticator's process is even alive.
                try {
                    ActivityManager am = (ActivityManager) mContext.getSystemService(Context.ACTIVITY_SERVICE);
                    List<ActivityManager.RunningAppProcessInfo> procs = am == null ? null : am.getRunningAppProcesses();
                    if (procs == null) {
                        Log.e(TS_ACCT, "NO CALLBACK proc list null");
                    } else {
                        for (ActivityManager.RunningAppProcessInfo proc : procs) {
                            Log.e(TS_ACCT, "NO CALLBACK proc pid=" + proc.pid + " process=" + proc.processName + " uid=" + proc.uid);
                        }
                    }
                } catch (Exception e) {
                    Log.e(TS_ACCT, "NO CALLBACK proc dump FAILED " + e);
                }
            }
        };

        IAccountAuthenticator mAuthenticator = null;

        private final boolean mStripAuthTokenFromResult;
        protected final BUserAccounts mAccounts;

        public Session(BUserAccounts accounts, IAccountManagerResponse response, String accountType,
                       boolean expectActivityLaunch, boolean stripAuthTokenFromResult, String accountName,
                       boolean authDetailsRequired) {
            this(accounts, response, accountType, expectActivityLaunch, stripAuthTokenFromResult,
                    accountName, authDetailsRequired, false );
        }

        public Session(BUserAccounts accounts, IAccountManagerResponse response, String accountType,
                       boolean expectActivityLaunch, boolean stripAuthTokenFromResult, String accountName,
                       boolean authDetailsRequired, boolean updateLastAuthenticatedTime) {
            super();
            
            if (accountType == null) throw new IllegalArgumentException("accountType is null");
            mAccounts = accounts;
            mStripAuthTokenFromResult = stripAuthTokenFromResult;
            mResponse = response;
            mAccountType = accountType;
            mExpectActivityLaunch = expectActivityLaunch;
            mCreationTime = SystemClock.elapsedRealtime();
            mAccountName = accountName;
            mAuthDetailsRequired = authDetailsRequired;
            mUpdateLastAuthenticatedTime = updateLastAuthenticatedTime;

            synchronized (mSessions) {
                mSessions.put(toString(), this);
            }
            if (response != null) {
                try {
                    response.asBinder().linkToDeath(this, 0 );
                } catch (RemoteException e) {
                    mResponse = null;
                    binderDied();
                }
            }
        }

        IAccountManagerResponse getResponseAndClose() {
            if (mResponse == null) {
                
                return null;
            }
            IAccountManagerResponse response = mResponse;
            close(); 
            return response;
        }

        
        protected boolean checkKeyIntent(int authUid, Intent intent) {
            
            
            if (intent.getClipData() == null) {
                intent.setClipData(ClipData.newPlainText(null, null));
            }
            intent.setFlags(intent.getFlags() & ~(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION));
            // TwinSpace, 2026-11-28 (TS_ACCT): log the full intent,
            // component and resolve result so an "invalid intent"
            // failure shows exactly why -- which activity, which
            // package, whether it resolved at all.
            Log.e(TS_ACCT, "checkKeyIntent type=" + mAccountType + " intent=" + intent + " component=" + intent.getComponent() + " action=" + intent.getAction() + " package=" + intent.getPackage() + " userId=" + mAccounts.userId);
            long bid = Binder.clearCallingIdentity();
            try {
                ResolveInfo resolveInfo = mPms.resolveActivity(intent, 0, null, mAccounts.userId);
                if (resolveInfo == null) {
                    Log.e(TS_ACCT, "checkKeyIntent FAILED type=" + mAccountType + " component=" + intent.getComponent() + " action=" + intent.getAction() + " (resolveActivity returned null for user " + mAccounts.userId + ")");
                    return false;
                }
                Log.d(TS_ACCT, "checkKeyIntent OK type=" + mAccountType + " component=" + intent.getComponent() + " resolved=" + (resolveInfo.activityInfo != null ? resolveInfo.activityInfo.name : "null") + " pkg=" + (resolveInfo.activityInfo != null ? resolveInfo.activityInfo.packageName : "null"));
                return true;
            } finally {
                Binder.restoreCallingIdentity(bid);
            }
        }

        private void close() {
            synchronized (mSessions) {
                if (mSessions.remove(toString()) == null) {
                    
                    return;
                }
            }
            if (mResponse != null) {
                
                mResponse.asBinder().unlinkToDeath(this, 0 );

                
                mResponse = null;
            }
            cancelTimeout();
            unbind();
        }

        @Override
        public void binderDied() {
            mResponse = null;
            close();
        }

        protected String toDebugString() {
            return toDebugString(SystemClock.elapsedRealtime());
        }

        protected String toDebugString(long now) {
            return "Session: expectLaunch " + mExpectActivityLaunch
                    + ", connected " + (mAuthenticator != null)
                    + ", stats (" + mNumResults + "/" + mNumRequestContinued
                    + "/" + mNumErrors + ")"
                    + ", lifetime " + ((now - mCreationTime) / 1000.0);
        }

        void bind() {
            Log.d(TS_ACCT, "Session.bind type=" + mAccountType + " user=" + mAccounts.userId);
            if (Log.isLoggable(TAG, Log.VERBOSE)) {
                Log.v(TAG, "initiating bind to authenticator type " + mAccountType);
            }
            boolean bound = bindToAuthenticator(mAccountType);
            if (!bound) {
                Log.e(TS_ACCT, "Session.bind FAILED type=" + mAccountType + " (bind failure)");
                if ("com.google".equals(mAccountType)) {
                    showSignInError("TwinSpace: Google sign-in failed — could not start the login service");
                }
                Log.d(TAG, "bind attempt failed for " + toDebugString());
                onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION, "bind failure");
            } else {
                // TwinSpace, 2026-11-29 (TS_ACCT): arm the 20s
                // watchdog. It only logs; it never cancels anything.
                // onResult/onError disarm it (see below).
                mHandler.postDelayed(mWatchdogRunnable, WATCHDOG_TIMEOUT_MS);
            }
        }

        private void unbind() {
            if (mAuthenticator != null) {
                mAuthenticator = null;
                mContext.unbindService(this);
            }
        }

        public void cancelTimeout() {
            mHandler.removeMessages(MESSAGE_TIMED_OUT, this);
        }

        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            Log.d(TS_ACCT, "onServiceConnected " + name + " type=" + mAccountType);
            mAuthenticator = IAccountAuthenticator.Stub.asInterface(service);
            try {
                run();
            } catch (RemoteException e) {
                Log.e(TS_ACCT, "Session.run RemoteException type=" + mAccountType, e);
                onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION,
                        "remote exception");
            } catch (SecurityException e) {
                // TwinSpace, 2026-11-27 (B3): if the authenticator
                // rejects the caller, the binder call throws
                // SecurityException, a RuntimeException that the
                // RemoteException catch above would miss, and the
                // session would hang until timeout with no visible
                // error. Surface it as an error instead. (Correction
                // 2026-11-27: the caller IS spoofed. BinderHook.cpp
                // hooks Binder.getCallingUid() in guest processes and
                // routes it through BoxCore::getCallingUid to
                // NativeCore.getCallingUid, which remaps the host
                // server process's UID to the calling virtual app's
                // UID (BlackBoxCore.getCallingBUid); and
                // IActivityManagerProxy.checkPermission auto-grants
                // ACCOUNT_MANAGER to guests. So a SecurityException
                // here would mean the authenticator checks something
                // stricter than the UID/permission, e.g. the system
                // UID or a signature permission.)
                Log.e(TS_ACCT, "Session.run SecurityException type=" + mAccountType + " (authenticator rejected the caller?)", e);
                if ("com.google".equals(mAccountType)) {
                    showSignInError("TwinSpace: Google sign-in blocked — the login service refused the request");
                }
                onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION,
                        "security exception: " + e.getMessage());
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            mAuthenticator = null;
            IAccountManagerResponse response = getResponseAndClose();
            if (response != null) {
                try {
                    response.onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION,
                            "disconnected");
                } catch (RemoteException e) {
                    if (Log.isLoggable(TAG, Log.VERBOSE)) {
                        Log.v(TAG, "Session.onServiceDisconnected: "
                                + "caught RemoteException while responding", e);
                    }
                }
            }
        }

        public abstract void run() throws RemoteException;

        public void onTimedOut() {
            IAccountManagerResponse response = getResponseAndClose();
            if (response != null) {
                try {
                    response.onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION,
                            "timeout");
                } catch (RemoteException e) {
                    if (Log.isLoggable(TAG, Log.VERBOSE)) {
                        Log.v(TAG, "Session.onTimedOut: caught RemoteException while responding",
                                e);
                    }
                }
            }
        }

        @Override
        public void onResult(Bundle result) {
            mNumResults++;
            // TwinSpace, 2026-11-29 (TS_ACCT): a callback arrived --
            // disarm the 20s watchdog.
            mCallbackReceived = true;
            mHandler.removeCallbacks(mWatchdogRunnable);
            // TwinSpace, 2026-11-29 (TS_ACCT): log EVERY callback,
            // not just ones with a KEY_INTENT -- a null/empty bundle
            // or an error bundle is silent otherwise, and the Play
            // Store just retries with no clue why.
            Log.d(TS_ACCT, "Session.onResult type=" + mAccountType
                    + " resultNull=" + (result == null)
                    + " hasIntent=" + (result != null && result.containsKey(AccountManager.KEY_INTENT))
                    + " hasAccount=" + (result != null && result.containsKey(AccountManager.KEY_ACCOUNT_NAME))
                    + " errorCode=" + (result != null ? result.getInt(AccountManager.KEY_ERROR_CODE, -1) : -1)
                    + " errorMsg=" + (result != null ? result.getString(AccountManager.KEY_ERROR_MESSAGE) : "null")
                    + " keys=" + (result != null ? result.keySet() : "null")
                    + " elapsedMs=" + (SystemClock.elapsedRealtime() - mCreationTime));
            Intent intent = null;
            if (result != null) {
                boolean isSuccessfulConfirmCreds = result.getBoolean(
                        AccountManager.KEY_BOOLEAN_RESULT, false);
                boolean isSuccessfulUpdateCredsOrAddAccount =
                        result.containsKey(AccountManager.KEY_ACCOUNT_NAME)
                                && result.containsKey(AccountManager.KEY_ACCOUNT_TYPE);
                
                
                
                boolean needUpdate = mUpdateLastAuthenticatedTime
                        && (isSuccessfulConfirmCreds || isSuccessfulUpdateCredsOrAddAccount);
                if (needUpdate || mAuthDetailsRequired) {
                    boolean accountPresent = isAccountPresentForCaller(mAccountName, mAccountType, mAccounts.userId);
                    if (needUpdate && accountPresent) {
                        updateLastAuthenticatedTime(mAccounts, new Account(mAccountName, mAccountType));
                    }
                    if (mAuthDetailsRequired) {
                        long lastAuthenticatedTime = -1;
                        if (accountPresent) {
                            lastAuthenticatedTime = mAccounts
                                    .findAccountLastAuthenticatedTime(
                                            new Account(mAccountName, mAccountType));
                        }
                        result.putLong(AccountManager.KEY_LAST_AUTHENTICATED_TIME,
                                lastAuthenticatedTime);
                    }
                }
            }
            if (result != null
                    && (intent = result.getParcelable(AccountManager.KEY_INTENT)) != null) {
                Log.d(TS_ACCT, "onResult KEY_INTENT type=" + mAccountType + " component=" + intent.getComponent() + " action=" + intent.getAction());
                if (!checkKeyIntent(
                        Binder.getCallingUid(),
                        intent)) {
                    Log.e(TS_ACCT, "onResult checkKeyIntent FAILED type=" + mAccountType + " component=" + intent.getComponent() + " (sign-in activity not resolvable in the clone)");
                    if ("com.google".equals(mAccountType)) {
                        showSignInError("TwinSpace: Google sign-in failed — the login screen could not be opened");
                    }
                    onError(AccountManager.ERROR_CODE_INVALID_RESPONSE,
                            "invalid intent in bundle returned");
                    return;
                }
                Log.d(TS_ACCT, "onResult checkKeyIntent OK type=" + mAccountType + " component=" + intent.getComponent());
            }
            if (result != null
                    && !TextUtils.isEmpty(result.getString(AccountManager.KEY_AUTHTOKEN))) {
                String accountName = result.getString(AccountManager.KEY_ACCOUNT_NAME);
                String accountType = result.getString(AccountManager.KEY_ACCOUNT_TYPE);
                if (!TextUtils.isEmpty(accountName) && !TextUtils.isEmpty(accountType)) {
                    Account account = new Account(accountName, accountType);


                }
            }
            IAccountManagerResponse response;
            if (mExpectActivityLaunch && result != null
                    && result.containsKey(AccountManager.KEY_INTENT)) {
                response = mResponse;
            } else {
                response = getResponseAndClose();
            }
            if (response != null) {
                try {
                    if (result == null) {
                        if (Log.isLoggable(TAG, Log.VERBOSE)) {
                            Log.v(TAG, getClass().getSimpleName()
                                    + " calling onError() on response " + response);
                        }
                        response.onError(AccountManager.ERROR_CODE_INVALID_RESPONSE,
                                "null bundle returned");
                    } else {
                        if (mStripAuthTokenFromResult) {
                            result.remove(AccountManager.KEY_AUTHTOKEN);
                        }
                        if (Log.isLoggable(TAG, Log.VERBOSE)) {
                            Log.v(TAG, getClass().getSimpleName()
                                    + " calling onResult() on response " + response);
                        }
                        if ((result.getInt(AccountManager.KEY_ERROR_CODE, -1) > 0) &&
                                (intent == null)) {
                            
                            response.onError(result.getInt(AccountManager.KEY_ERROR_CODE),
                                    result.getString(AccountManager.KEY_ERROR_MESSAGE));
                        } else {
                            response.onResult(result);
                        }
                    }
                } catch (RemoteException e) {
                    
                    if (Log.isLoggable(TAG, Log.VERBOSE)) {
                        Log.v(TAG, "failure while notifying response", e);
                    }
                }
            }
        }

        @Override
        public void onRequestContinued() {
            mNumRequestContinued++;
            // TwinSpace, 2026-11-29 (TS_ACCT): log it with the elapsed
            // time since addAccount, like onResult/onError.
            Log.d(TS_ACCT, "Session.onRequestContinued type=" + mAccountType + " elapsedMs=" + (SystemClock.elapsedRealtime() - mCreationTime));
        }

        @Override
        public void onError(int errorCode, String errorMessage) {
            mNumErrors++;
            // TwinSpace, 2026-11-29 (TS_ACCT): a callback arrived --
            // disarm the 20s watchdog.
            mCallbackReceived = true;
            mHandler.removeCallbacks(mWatchdogRunnable);
            // TwinSpace, 2026-11-29 (TS_ACCT): onError was silent --
            // log it so a rejected/failed authenticator call shows.
            Log.e(TS_ACCT, "Session.onError type=" + mAccountType + " code=" + errorCode + " msg=" + errorMessage + " elapsedMs=" + (SystemClock.elapsedRealtime() - mCreationTime));
            IAccountManagerResponse response = getResponseAndClose();
            if (response != null) {
                if (Log.isLoggable(TAG, Log.VERBOSE)) {
                    Log.v(TAG, getClass().getSimpleName()
                            + " calling onError() on response " + response);
                }
                try {
                    response.onError(errorCode, errorMessage);
                } catch (RemoteException e) {
                    if (Log.isLoggable(TAG, Log.VERBOSE)) {
                        Log.v(TAG, "Session.onError: caught RemoteException while responding", e);
                    }
                }
            } else {
                if (Log.isLoggable(TAG, Log.VERBOSE)) {
                    Log.v(TAG, "Session.onError: already closed");
                }
            }
        }

        
        private boolean bindToAuthenticator(String authenticatorType) {
            Log.d(TS_ACCT, "bindToAuthenticator type=" + authenticatorType);
            AuthenticatorInfo authenticatorInfo = mAuthenticatorCache.authenticators.get(authenticatorType);
            if (authenticatorInfo == null) {
                // TwinSpace, 2026-11-27: log this as an error, not just
                // verbose -- a missing com.google authenticator is exactly
                // why tapping "Sign in" in the cloned Play Store does
                // nothing (addAccount fails with "bind failure"). The
                // cached types show which authenticators the virtual PM
                // actually discovered from the in-VA GMS install.
                Log.e(TS_ACCT, "bindToAuthenticator NO AUTHENTICATOR type=" + authenticatorType
                        + "; cached types: " + mAuthenticatorCache.authenticators.keySet());
                Log.e(TAG, "no authenticator for " + authenticatorType
                        + "; cached types: " + mAuthenticatorCache.authenticators.keySet());
                if ("com.google".equals(authenticatorType)) {
                    showSignInError("TwinSpace: Google sign-in unavailable — no login service found in the clone");
                }
                if (Log.isLoggable(TAG, Log.VERBOSE)) {
                    Log.v(TAG, "there is no authenticator for " + authenticatorType
                            + ", bailing out");
                }
                return false;
            }








            Intent intent = new Intent();
            intent.setAction(AccountManager.ACTION_AUTHENTICATOR_INTENT);
            ComponentName componentName = new ComponentName(authenticatorInfo.serviceInfo.packageName, authenticatorInfo.serviceInfo.name);
            intent.setComponent(componentName);

            intent.putExtra("_B_|_UserId", mAccounts.userId);

            if (Log.isLoggable(TAG, Log.VERBOSE)) {
                Log.v(TAG, "performing bindService to " + componentName);
            }
            int flags = Context.BIND_AUTO_CREATE;



            boolean bound = mContext.bindService(intent, this, flags);
            Log.d(TS_ACCT, "bindService to " + componentName + " ok=" + bound + " user=" + mAccounts.userId);
            if (!bound) {
                Log.e(TS_ACCT, "bindService FAILED to " + componentName);
                Log.e(TAG, "bindService to " + componentName + " failed");
                if ("com.google".equals(authenticatorType)) {
                    showSignInError("TwinSpace: Google sign-in failed — could not start the login service");
                }
                if (Log.isLoggable(TAG, Log.VERBOSE)) {
                    Log.v(TAG, "bindService to " + componentName + " failed");
                }
                return false;
            }

            return true;
        }
    }

    private void onResult(IAccountManagerResponse response, Bundle result) {
        if (result == null) {
            Log.e(TAG, "the result is unexpectedly null", new Exception());
        }
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            Log.v(TAG, getClass().getSimpleName() + " calling onResult() on response "
                    + response);
        }
        try {
            response.onResult(result);
        } catch (RemoteException e) {
            
            
            if (Log.isLoggable(TAG, Log.VERBOSE)) {
                Log.v(TAG, "failure while notifying response", e);
            }
        }
    }


    private boolean updateLastAuthenticatedTime(BUserAccounts userAccounts, Account account) {
        userAccounts.updateLastAuthenticatedTime(account);
        return true;
    }

    private String getCallingPackageName() {
        int callingPid = Binder.getCallingPid();
        ProcessRecord processByPid = BProcessManagerService.get().findProcessByPid(callingPid);
        if (processByPid == null)
            throw new IllegalArgumentException("ProcessRecord is null, PID: " + callingPid);
        return processByPid.getPackageName();
    }
}
