package top.niunaijun.blackboxa.data

import android.util.Log
import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.system.user.BUserInfo
import top.niunaijun.blackbox.fake.frameworks.BAccountManager
import top.niunaijun.blackbox.fake.frameworks.BUserManager
import top.niunaijun.blackbox.fake.frameworks.BlackManager
import top.niunaijun.blackboxa.R
import top.niunaijun.blackboxa.app.AppManager
import top.niunaijun.blackboxa.bean.GmsBean
import top.niunaijun.blackboxa.bean.GmsInstallBean
import top.niunaijun.blackboxa.location.TwinSpaceLocation
import top.niunaijun.blackboxa.util.getString


class GmsRepository {

    private val TAG = "GmsRepository"

    suspend fun getGmsInstalledList(mInstalledLiveData: MutableLiveData<List<GmsBean>>) {
        val userList = arrayListOf<GmsBean>()

        try {
            // A real empty Space list is definitive. During a server restart
            // retry only a missing connection, respecting its backoff.
            var users: List<BUserInfo>? = null
            for (attempt in 0..3) {
                if (attempt > 0) delay(BlackManager.RETRY_TIMEOUT_MS)
                try {
                    users = BUserManager.get().getUsersIfAvailable()
                    if (users != null) break
                } catch (e: android.os.RemoteException) {
                    Log.w(TAG, "GMS_SPACE_SERVICE_DISCONNECTED")
                }
            }
            if (users == null) {
                Log.w(TAG, "GMS_SPACE_SERVICE_UNAVAILABLE")
            } else if (users.isEmpty()) {
                Log.w(TAG, "getGmsInstalledList: no users found")
            }

            users?.forEach {
                try {
                    val userId = it.id
                    val userName =
                        AppManager.mRemarkSharedPreferences.getString("Remark$userId", "User $userId") ?: "User $userId"
                    val isInstalled = try {
                        BlackBoxCore.get().isInstallGms(userId)
                    } catch (e: Exception) {
                        Log.e(TAG, "getGmsInstalledList: isInstallGms failed for user $userId: ${e.message}")
                        false
                    }
                    val bean = GmsBean(userId, userName, isInstalled)
                    userList.add(bean)
                } catch (e: Exception) {
                    Log.e(TAG, "getGmsInstalledList: error processing user ${it?.id}: ${e.message}")
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "getGmsInstalledList: unexpected error: ${e.message}")
        } finally {
            // Always post, even on failure, so the loading indicator
            // dismisses and the screen never stays stuck on loading.
            mInstalledLiveData.postValue(userList)
        }
    }

    /**
     * TwinSpace, 2026-11-27: diagnostic for the GMS Manager screen --
     * which account-authenticator types the virtual PackageManager found
     * in the in-VA Google install. "com.google" must be in the list for
     * Google sign-in to work; an empty list (or one without com.google)
     * is exactly why tapping "Sign in" in the cloned Play Store does
     * nothing. Runs on the caller's (IO) thread; always posts.
     *
     * Correction 2026-11-27: the authenticator cache lives in the
     * :black SERVER process. The old code called the static
     * BAccountManagerService.getCachedAuthenticatorTypes(), which reads
     * the MAIN process's own (empty, never-started) service singleton
     * and always returned an empty list here -- so the "Google
     * authenticator not found" line was a FALSE NEGATIVE. Ask the
     * server over the binder instead (BAccountManager is already
     * proxied to the server's getAuthenticatorTypes()).
     */
    fun getAuthenticatorTypes(mAuthenticatorTypesLiveData: MutableLiveData<List<String>>) {
        val types = try {
            BAccountManager.get().getAuthenticatorTypes()
                ?.mapNotNull { it?.type } ?: emptyList()
        } catch (e: Exception) {
            Log.e(TAG, "getAuthenticatorTypes failed: ${e.message}")
            emptyList<String>()
        }
        mAuthenticatorTypesLiveData.postValue(types)
    }

    fun installGms(
        userID: Int,
        mUpdateInstalledLiveData: MutableLiveData<GmsInstallBean>
    ) {
        val installResult = BlackBoxCore.get().installGms(userID)

        // A partial failure can still have added packages. Re-query on return.
        spacesDirty = true
        if (installResult.success) {
            // The newly installed Google apps would otherwise stay on
            // "Real Location". Give them the global fake location (only
            // when it is turned on).
            TwinSpaceLocation.applyLocationIfEnabled(BlackBoxCore.getContext())
        }

        val result = if (installResult.success) {
            getString(R.string.install_success)
        } else {
            getString(R.string.install_fail, installResult.msg)
        }

        val bean = GmsInstallBean(userID,installResult.success,result)
        mUpdateInstalledLiveData.postValue(bean)
    }

    fun uninstallGms(
        userID: Int,
        mUpdateInstalledLiveData: MutableLiveData<GmsInstallBean>
    ) {
        var isSuccess = false
        if (BlackBoxCore.get().isInstallGms(userID)) {
            isSuccess = BlackBoxCore.get().uninstallGms(userID)
        }

        spacesDirty = true

        val result = if (isSuccess) {
            getString(R.string.uninstall_success)
        } else {
            getString(R.string.uninstall_fail)
        }

        val bean = GmsInstallBean(userID,isSuccess,result)

        mUpdateInstalledLiveData.postValue(bean)
    }

    companion object {
        /**
         * Set after a GMS install/uninstall attempt (GMS Manager path).
         * MainActivity.refreshSpaces() checks it: a GMS change adds or
         * removes apps inside an existing space without changing the
         * user list, so the "nothing changed" early-return must not
         * skip the reload. Cleared by refreshSpaces() once acted on.
         */
        @Volatile
        var spacesDirty = false
    }
}