"""Account-free smoke test. Only a named, disposable CI emulator may run it."""
import os
import re
import subprocess
import sys
import time
from pathlib import Path
from xml.etree import ElementTree as ET

HOST = "com.twinspace.cloner"
STORE = "com.android.vending"
SIGNALS = {
    "SERVER_RESTART": r"UserManager service died|PackageManager service died|DeadObjectException",
    "GMS_SELF_CHECK_ERROR": r"GmsCore self-check failed",
    "SERVICE_CACHE_EMPTY": r"0 authenticators cached:",
    "SERVER_NATIVE_CRASH": r"Fatal signal \d+.*cloner:black",
    "GMS_PERMISSION_ERROR": r"SecurityException.*(?:com\.android\.vending|com\.google\.android\.gms)",
    "GMS_MISSING_CLASS": r"ClassNotFoundException.*com\.google\.android\.",
    "APP_PROCESS_ERROR": r"FATAL EXCEPTION:.*|ANR in com\.twinspace\.cloner",
    "TLS_FAILURE": r"SSLHandshakeException|CertPathValidatorException",
    "CONNECTION_ERROR": r"(?:java\.net\.)?ConnectException|ERR_CONNECTION_[A-Z_]+",
    "NO_CONNECTIVITY": r"ERR_INTERNET_DISCONNECTED|Network is unreachable|No route to host",
    "WEB_ERROR": r"net::ERR_[A-Z_]+",
    "SETUP_RECONNECT": r"GMS_SETUP_RECONNECT",
    "SETUP_DISCONNECTED": r"GMS_SETUP_DISCONNECTED",
    "SETUP_EXCEPTION": r"GMS_SETUP_EXCEPTION",
    "SETUP_INCOMPLETE": r"GMS_SETUP_INCOMPLETE",
    "SETUP_REJECTED": r"GMS_SETUP_REJECTED",
    "NO_SPACES": r"getGmsInstalledList: no users found",
    "SPACE_SERVICE_PENDING": r"GMS_SPACE_SERVICE_(?:DISCONNECTED|UNAVAILABLE)",
    "STORE_LAUNCH_REQUEST": r"launchApk pkg=com\.android\.vending\b",
    "STORE_SPLASH": r"LauncherActivity.onCreate\(\) for package: com\.android\.vending\b",
    "DISPATCH_WAIT": r"Activity service unavailable, waiting for reconnect",
    "DISPATCH_FAILED": r"Activity dispatch (?:failed|unavailable)",
    "DISPATCH_SENT": r"Activity dispatch submitted",
    "LAUNCH_TIMEOUT": r"Launch timed out for com\.android\.vending\b",
    "MISSING_ACTIVITY": r"launchApk: no launch intent for pkg=|startActivityLocked: resolveInfo NULL",
    "SPACE_READ_ERROR": r"getGmsInstalledList: (?:error|unexpected|isInstallGms failed)",
    "SPACE_SERVICE_ERROR": r"UserManager service (?:is null|died)|Exception in getUsers",
    "SPACE_PRESENT": r"getVmInstallList: userId=\d+, total users=[1-9]",
    "STORE_ADDED": r"First app: com\.android\.vending\b",
    "GMS_REGISTERED": r"GmsCore self-check: com\.google authenticator FOUND",
    "GMS_UNREGISTERED": r"GmsCore self-check: com\.google authenticator MISSING",
    "ABI_INCOMPATIBLE": r"wrong ELF class|unexpected e_machine|is for EM_|unsupported ABI",
    "LOADER_ERROR": r"Failed to load native library|failed to load libblackbox",
    "INSTALL_ERROR": r"InstallResult.*(?:fail|error|not support|missing)|Error installing APK",
    "NO_PACKAGE_SERVICE": r"PackageManager service is null|using fallback isInstalled",
    "NO_RENDER": r"No adapter attached|No layout manager attached",
    "SIGNATURE_MISSING": r"com.android.vending has null signatures",
    "SIGNATURE_INVALID": r"Google Play Store, but its signature is invalid",
    "SERVICE_INVALID": r"statusCode=SERVICE_INVALID\b",
    "UNTRUSTED_LAUNCHER": r"untrusted launcher: com\.twinspace\.cloner",
    "AUTHENTICATOR_MISSING": r"NO AUTHENTICATOR type=com.google",
    "ACCOUNT_REQUEST": r"TS_ACCT.*addAccount type=com.google",
    "AUTHENTICATOR_CALLED": r"TS_ACCT[^\n]*IAccountAuthenticator\.addAccount type=com\.google\b",
    "AUTHENTICATOR_RETURNED": r"onResult KEY_INTENT type=com\.google\b",
    "ACCOUNT_UI_RESOLVED": r"onResult checkKeyIntent OK type=com\.google\b",
    "ACCOUNT_UI_REJECTED": r"onResult checkKeyIntent FAILED type=com\.google\b",
    "ACCOUNT_ERROR": r"Session.onError type=com.google|addAccount failed",
    "NO_CALLBACK": r"NO CALLBACK type=com.google",
    "CHECKIN_UNAVAILABLE": r"Unable to fetch checkin consistency token",
    "CHECKIN_TIMEOUT": r"Checkin timed out",
    "CHECKIN_FAILED": r"checkinResult=false|setCheckinResult.*false",
    "CHECKIN_OK": r"checkinResult=true|setCheckinResult.*true",
    "PRE_ADD_ERROR": r"PreAddAccount.*RESULT_ERROR",
    "DNS_ERROR": r"UnknownHostException",
    "NETWORK_TIMEOUT": r"SocketTimeoutException",
    "NATIVE_LOAD": r"UnsatisfiedLinkError|dlopen failed",
    "NATIVE_CRASH": r"Fatal signal \d+.*(?:space\.cloner|twinspace)",
    "APP_CRASH": r"FATAL EXCEPTION[\s\S]{0,220}?Process: com\.twinspace\.cloner",
}
ERROR_TEXT = ("something went wrong", "couldn’t sign in", "couldn't sign in",
              "couldn’t connect", "problem communicating with google", "try again later")
STAGE = "boot"
LAST = []


class Failed(Exception):
    pass


def report(message):
    print(message, flush=True)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with Path(os.environ["GITHUB_STEP_SUMMARY"]).open("a", encoding="utf8") as f:
            print("- " + message, file=f)


def signals(log):
    # Never persist account identifiers, UI dumps, tokens or raw logcat.
    return {name for name, pattern in SIGNALS.items() if re.search(pattern, log, re.I)}


def adb(*args, timeout=18):
    try:
        result = subprocess.run(["adb", "-s", "emulator-5554", *args], timeout=timeout,
                                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=True)
        return result.stdout.decode("utf8", "replace")
    except (subprocess.TimeoutExpired, subprocess.CalledProcessError):
        raise Failed("ADB_COMMAND_FAILED") from None


# Look only at known exception types and fixed failure messages. Never emit
# stack frames, arbitrary exception text or the crashed process's arguments.
CRASH_MARKERS = {
    "ANDROID_RUNTIME": r"FATAL EXCEPTION:",
    "PROCESS_TWINSPACE": r"Process: com\.twinspace\.cloner\b",
    "PROCESS_STORE": r"Process: com\.android\.vending\b",
    "PROCESS_SERVICES": r"Process: com\.google\.android\.gms\b",
    "PROCESS_FRAMEWORK": r"Process: com\.google\.android\.gsf\b",
    "SECURITY_EXCEPTION": r"SecurityException\b",
    "PERMISSION_DENIAL": r"Permission denial|requires .*permission|permission denied",
    "PRIVILEGED_OPERATION": r"only (?:the )?system|privileged permission|signature permission",
    "CALLER_IDENTITY": r"does not belong to|unknown calling package|does not match (?:the )?calling",
    "PACKAGE_UID": r"\bpackage\b.*\buid\b|\buid\b.*\bpackage\b",
    "ATTRIBUTION": r"AttributionSource|attribution tag|attribution chain",
    "CERTIFICATE_CHECK": r"GoogleSignatureVerifier|signatures? (?:do not match|mismatch|invalid)|GoogleCertificates",
    "PLATFORM_BINDER": r"android\.os\.Parcel\.(?:createException|readException)",
    "RESTRICTED_API": r"\bnot (?:allowed|permitted|authorized)\b|access denied",
    "TASK_REORDER": r"\bREORDER_TASKS\b",
    "PROTECTION_QUERY": r"\bQUERY_ADVANCED_PROTECTION_MODE\b",
    "RECEIVER_REGISTRATION": r"RECEIVER_(?:NOT_)?EXPORTED|registerReceiver",
    "APP_OPS": r"\bAppOpsManager\b|\bIAppOpsService\b",
    "WINDOW_POLICY": r"\bWindowManagerService\b|permission denied for window type",
    "PACKAGE_POLICY": r"\bPackageManagerService\b|IPackageManager\$Stub",
    "SYSTEM_SETTINGS": r"\bWRITE_SECURE_SETTINGS\b|SettingsProvider",
    "PLATFORM_ID_CHECK": r"not in uid|not owned by uid|uid mismatch|not associated with uid"
                         r"|does not match uid|does not match the given uid|not registered under uid"
                         r"|not the same as the caller|package .* does not match|not a valid package"
                         r"|package .* doesn't belong|not from uid|package .* not in uid",
    "ACCOUNT_POLICY": r"AccountManagerService|IAccountManager\$Stub",
    "FOREGROUND_POLICY": r"\bstartForeground\b|ForegroundServiceTypeException",
    "NOTIFICATIONS": r"NotificationManagerService|INotificationManager\$Stub",
    "USER_BOUNDARY": r"INTERACT_ACROSS_USERS|access user \d+",
    "PACKAGE_MISSING": r"NameNotFoundException",
    "NULL_REFERENCE": r"NullPointerException",
    "MISSING_METHOD": r"NoSuchMethod(?:Error|Exception)",
    "MISSING_CLASS": r"NoClassDefFoundError|ClassNotFoundException",
    "BAD_PARCEL": r"BadParcelableException|ParcelFormatException",
    "BACKGROUND_LIMIT": r"ForegroundServiceStartNotAllowedException|BackgroundServiceStartNotAllowedException",
    "PROVIDER_START": r"Unable to get provider|Failed to find provider",
    "SERVICE_START": r"Unable to (?:start|create) service",
    "APP_START": r"Unable to (?:instantiate|create) application",
    "ACTIVITY_START": r"Unable to (?:start|instantiate) activity",
    "BINDER_DIED": r"DeadObjectException|DeadSystemException",
    "LINK_ERROR": r"UnsatisfiedLinkError|dlopen failed",
    "MISSING_LIBRARY": r"library [^\n]+ not found|couldn.t find [^\n]+\.so",
    "MISSING_SYMBOL": r"cannot locate symbol|no implementation found",
    "LINK_NAMESPACE": r"not accessible for the namespace",
    "ENGINE_LIBRARY": r"\blibblackbox\.so\b",
    "ANDROID_RUNTIME_LIB": r"\blib(?:android_runtime|art|javacore)\.so\b",
    "ABI_MISMATCH": r"wrong ELF class|unexpected e_machine|is for EM_",
    "ILLEGAL_STATE": r"IllegalStateException",
    "BAD_ARGUMENT": r"IllegalArgumentException",
    "ILLEGAL_ACCESS": r"IllegalAccess(?:Error|Exception)",
    "SQLITE_ERROR": r"SQLite\w*Exception",
    "OUT_OF_MEMORY": r"OutOfMemoryError",
    "NATIVE_ABORT": r"SIGABRT|SIGSEGV",
    "WEBVIEW": r"android\.webkit\.|org\.chromium\.",
    "APP_FRAME": r"\bat top\.niunaijun\.blackboxa?\.",
}


# Only emit fixed Android API categories and source locations present in
# this checkout. Never print an arbitrary exception message or stack line.
API_GROUPS = {
    "ACTIVITY": "IActivityTaskManager IActivityManager ActivityTaskManager ActivityManager",
    "SERVICE_BIND": "bindService bindIsolatedService unbindService",
    "CONTENT": "ContentResolver ContentProvider IContentProvider ContentProviderProxy",
    "PERMISSIONS": "PermissionManager IPermissionManager enforceCallingPermission checkPermission",
    "IDENTITY": "checkPackage checkCallingPackage enforceCallingPackage enforcePackageName",
    "USER": "IUserManager UserManager getUserInfo",
    "TELEPHONY": "ITelephony ISub TelephonyManager SubscriptionManager",
    "NETWORK": "IConnectivityManager ConnectivityManager WifiManager IWifiManager",
    "STORAGE": "StorageManager IStorageManager",
    "SCHEDULER": "IJobScheduler JobSchedulerImpl IAlarmManager AlarmManager",
    "LOCATION": "LocationManager ILocationManager",
    "AUTH": "IAccountManager AccountManager CredentialManager ICredentialManager",
    "INTENT": "PendingIntent IntentSender",
    "PACKAGE": "PackageManager ApplicationPackageManager PackageInstaller",
    "START": "startActivity startActivityForResult startActivityAsUser",
    "CONTEXT": "ContextImpl ContextWrapper",
    "HARDWARE": "ISensorPrivacyManager SensorPrivacyManager BluetoothAdapter BluetoothManager",
    "APP_METADATA": "DeviceConfig DevicePolicyManager IDevicePolicyManager",
    "SETTINGS": "Settings SettingsProvider",
    "INPUT": "InputMethodManager IInputMethodManager InputManager",
    "NOTIFICATIONS": "NotificationManager INotificationManager",
    "UI_MODE": "UiModeManager IUiModeManager DisplayManager IDisplayManager",
    "MEDIA": "MediaRouter MediaSessionManager AudioManager IAudioService",
}
PROJECT = Path(__file__).resolve().parents[2]

# Fixed names only. This lab observes platform decisions and never grants
# permissions or substitutes another app's identity.
USER_CALLS = set("""
    getUserInfo getUserName isUserUnlocked getUserSerialNumber getUserHandle
    isProfile isManagedProfile isQuietModeEnabled getUserProfiles getProfiles
    getProfileParent getUsers getProfileIds getProfileType getUserType
    getUserRestrictions hasUserRestriction getUserProperties isUserRunning
    isUserOfType isUserSwitcherEnabled isHeadlessSystemUserMode isUserForeground
    isRestrictedProfile isDemoUser isAdminUser isSystemUser
    getUserCount getUserCreationTime getUserAccount
    getApplicationRestrictionsForUser getApplicationRestrictions getAccount
    getProfileIdsExcludingHidden getProfileIdsWithDisabled getUserBadgeLabelResId
    getMainUserId getUserIcon getUserIconBadgeResId getUserBadgeColor getUserStartRealtime
    getUserUnlockRealtime isUserNameSet isUserAdmin isPreCreated isGuestUser
    someUserHasAccount someUserHasSeedAccount isUserVisible isUserRunningOrStopping
    isUserUnlockingOrUnlocked isSameProfileGroup isProfileOf
    canAddMoreUsers canAddMoreProfilesToUser isUserAMonkey
    getDefaultGuestRestrictions getUserRestrictionSources hasBaseUserRestriction
    getUserSwitchability getUserPropertiesCopy getUserHandles getVisibleUsers getProfileParentId
    createContextAsUser createPackageContextAsUser bindServiceAsUser
    sendBroadcastAsUser registerReceiverAsUser startServiceAsUser
""".split())
PERMISSIONS = set("""
    MANAGE_USERS QUERY_USERS CREATE_USERS INTERACT_ACROSS_USERS
    INTERACT_ACROSS_USERS_FULL INTERACT_ACROSS_PROFILES GET_ACCOUNTS
    GET_ACCOUNTS_PRIVILEGED MANAGE_ACCOUNTS USE_CREDENTIALS MANAGE_PROFILE_AND_DEVICE_OWNERS
    READ_PRIVILEGED_PHONE_STATE READ_PHONE_STATE READ_DEVICE_CONFIG
    GET_APP_OPS_STATS PACKAGE_USAGE_STATS CHANGE_COMPONENT_ENABLED_STATE
    UPDATE_DEVICE_STATS WRITE_SECURE_SETTINGS QUERY_ADVANCED_PROTECTION_MODE
    MANAGE_DEVICE_ADMINS DUMP ACCESS_NETWORK_STATE READ_GSERVICES
""".split())


def security_sites(block):
    """Use only the SecurityException section, excluding outer wrapper frames."""
    tags = set()
    if "SecurityException" not in block:
        return tags
    cause = block.rsplit("SecurityException", 1)[-1]
    message = cause.split("\n", 1)[0].lower()
    message = re.sub(r"\S+@\S+|https?://\S+", "", message)
    for word in ("uid", "package", "permission", "signature", "caller", "exported",
                 "certificate", "denied", "requires", "identity", "privileged", "owner",
                 "attribution", "profile", "policy", "not allowed", "untrusted", "invalid"):
        if re.search(r"\b" + word + r"\b", message):
            tags.add("DENIAL_" + word.replace(" ", "_").upper())
    for name in PERMISSIONS.intersection(re.findall(r"\b[A-Z][A-Z_]+\b", message.upper())):
        tags.add("PERMISSION_" + name)
    frames = re.findall(r"\bat ([\w.$]+)\(([^()\r\n]+)\)", cause)
    for symbol, location in frames[:25]:
        if symbol.startswith(("android.", "com.android.internal.", "com.android.server.")):
            parts = set(re.split(r"[.$]", symbol))
            for name in parts.intersection(USER_CALLS):
                tags.add("CALL_" + name)
            for key, names in API_GROUPS.items():
                if parts.intersection(names.split()):
                    tags.add("API_" + key)
        if symbol.startswith("top.niunaijun.blackbox"):
            match = re.fullmatch(r"([A-Za-z]\w{0,55}\.(?:java|kt)):(\d{1,5})", location)
            if not match:
                continue
            name, number = match.groups()
            package = symbol.rsplit(".", 2)[0].split(".")
            for module in ("app", "Bcore"):
                source = PROJECT.joinpath(module, "src/main/java", *package, name)
                if source.is_file() and 0 < int(number) <= len(source.read_bytes().splitlines()):
                    tags.add("SOURCE_" + name + "_" + number)
    if frames:
        origin = frames[0][0]
        if origin.startswith("android."):
            tags.add("THROWN_BY_ANDROID")
        elif origin.startswith("top.niunaijun.blackbox"):
            tags.add("THROWN_BY_TWINSPACE")
        elif origin.startswith(("com.google.", "com.android.vending.")):
            tags.add("THROWN_BY_GOOGLE")
        else:
            tags.add("ORIGIN_UNCONFIRMED")
    return tags


def crash_markers(log):
    return {tag for tag, pattern in CRASH_MARKERS.items() if re.search(pattern, log, re.I)}


def crash_groups(log):
    """Group markers by individual AndroidRuntime exception, keeping no messages."""
    groups = set()
    for block in re.split(r"(?=FATAL EXCEPTION:)", log):
        if block.startswith("FATAL EXCEPTION:"):
            groups.add(tuple(sorted(crash_markers(block) | security_sites(block))))
    return sorted(groups)


def report_crashes(uid, phase):
    log = adb("logcat", "--uid=" + uid, "-b", "crash", "-d", "-v", "brief")
    groups = crash_groups(log)
    for group in groups[:8]:
        report(phase + " crash · " + ", ".join(group))
        if ({"ACTIVITY_START", "API_USER", "PROCESS_SERVICES", "SECURITY_EXCEPTION"} <= set(group)
                and {"PERMISSION_CREATE_USERS", "PERMISSION_MANAGE_USERS",
                     "PERMISSION_QUERY_USERS"}.intersection(group)):
            report(phase + " · Android denied a Play services user query at activity startup")
    if not groups:
        report(phase + " crash · " + (", ".join(sorted(crash_markers(log))) or "none"))


def app_events(uid):
    # Restrict even generic errors (such as a DNS timeout) to this app's UID.
    return signals(adb("logcat", "--uid=" + uid, "-b", "main", "-b", "crash", "-d", "-v", "brief"))


def snapshot():
    global LAST
    try:
        xml = adb("shell", "uiautomator dump /data/local/tmp/twin-ui.xml >/dev/null 2>&1 && "
                  "cat /data/local/tmp/twin-ui.xml; rm -f /data/local/tmp/twin-ui.xml")
        LAST = [n.attrib for n in ET.fromstring(xml.strip()).iter("node")]
    except (ET.ParseError, Failed):
        LAST = []
    return LAST


def key(node):
    return node.get("resource-id", "").split("/")[-1]


def labels(node):
    return [" ".join(node.get(k, "").lower().split()) for k in ("text", "content-desc")]


def find(nodes, *terms):
    for term in terms:
        for node in nodes:
            if term.startswith("#"):
                if key(node) == term[1:]:
                    return node
            elif term.lower() in labels(node):
                return node
    return None


def wait_for(*terms, seconds=36):
    until = time.monotonic() + seconds
    while time.monotonic() < until:
        nodes = snapshot()
        later = find(nodes, "Later", "Not now", "Don't allow", "Don’t allow")
        if later and STAGE in ("startup", "cloning", "home", "services"):
            tap(later)
            continue
        match = find(nodes, *terms)
        if match and match.get("enabled") != "false":
            return match
        time.sleep(0.55)
    raise Failed("EXPECTED_CONTROL_MISSING")


def tap(node):
    nums = re.findall(r"\d+", node.get("bounds", ""))
    if len(nums) != 4:
        raise Failed("CONTROL_HAS_NO_BOUNDS")
    left, top, right, bottom = map(int, nums)
    if right <= left or bottom <= top:
        raise Failed("CONTROL_NOT_VISIBLE")
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))
    time.sleep(0.7)


def stage(name):
    global STAGE
    STAGE = name
    report("Stage · " + name)


def login_result(nodes):
    text = " ".join(v for n in nodes for v in labels(n))
    if any(e in text for e in ERROR_TEXT):
        return "GOOGLE_ERROR_PAGE"
    # A button labelled 'Sign in' alone is the Play Store start page.
    if any(n.get("class", "").endswith("EditText") for n in nodes) and (
            "email or phone" in text or "forgot email" in text):
        return "EMAIL_SCREEN"
    return None


def outcome(screen, events, in_clone):
    for name in ("APP_CRASH", "NATIVE_CRASH", "APP_PROCESS_ERROR", "DISPATCH_FAILED",
                 "LAUNCH_TIMEOUT", "CHECKIN_TIMEOUT", "PRE_ADD_ERROR",
                 "CHECKIN_FAILED", "AUTHENTICATOR_MISSING", "ACCOUNT_UI_REJECTED", "ACCOUNT_ERROR"):
        if name in events:
            return name
    if screen == "EMAIL_SCREEN":
        if not in_clone or "ACCOUNT_REQUEST" not in events:
            return "CLONE_NOT_CONFIRMED"
        if events & {"SIGNATURE_MISSING", "SIGNATURE_INVALID"}:
            return "SIGNATURE_REGRESSION"
        return "EMAIL_SCREEN"
    return screen or "NO_EMAIL_SCREEN"


class SignInAttempt:
    def __init__(self):
        self.before = None
        self.screens = set()

    def start(self, uid):
        previous = app_events(uid)
        report("Before request · " + (", ".join(sorted(previous)) or "none"))
        report_crashes(uid, "Before request")
        # The workflow owns this fresh emulator. Mark the boundary immediately
        # before the tap so repeated events remain visible in both phases.
        adb("logcat", "-b", "main", "-b", "crash", "-c")
        self.before = previous

    def combined(self, latest):
        if self.before is None:
            return latest
        # Any earlier crash still fails the test. Only a fresh account request
        # can establish that the observed login belongs to this attempt.
        return (self.before - {"ACCOUNT_REQUEST", "AUTHENTICATOR_CALLED", "AUTHENTICATOR_RETURNED",
                               "ACCOUNT_UI_RESOLVED", "ACCOUNT_UI_REJECTED"}) | latest


def stable_store_tile():
    # Installing services refreshes and may reorder the grid asynchronously.
    # Check two consecutive layouts before tapping a moving target.
    previous = None
    until = time.monotonic() + 30
    while time.monotonic() < until:
        nodes = snapshot()
        later = find(nodes, "Later", "Not now", "Don't allow", "Don’t allow")
        if later and later.get("package") in (HOST, "com.android.permissioncontroller",
                                              "com.google.android.permissioncontroller"):
            previous = None
            tap(later)
            continue
        tile = find(nodes, "Google Play Store", "Play Store")
        if tile and tile.get("package") != HOST:
            raise Failed("FOREIGN_PLAY_STORE_ICON")
        bounds = (tile.get("bounds") if tile and find(nodes, "#spaceName")
                  and tile.get("enabled") != "false" else None)
        if bounds and previous == bounds:
            return tile
        previous = bounds
        time.sleep(0.55)
    raise Failed("CLONE_TILE_UNSTABLE")


def play_store(uid, attempt):
    stage("startup")
    adb("shell", "am", "start", "-W", "-n",
        HOST + "/top.niunaijun.blackboxa.view.main.WelcomeActivity", timeout=45)
    tap(wait_for("#newSpaceCard", "+ new space", seconds=58))
    stage("system-apps")
    tap(wait_for("System Apps"))
    tap(wait_for("#list_search", "Filter"))
    # Only enter the public package search term on TwinSpace's app picker.
    edit = next((n for n in snapshot() if n.get("class", "").endswith("EditText")
                 and n.get("package") == HOST), None)
    if not edit:
        raise Failed("SEARCH_FIELD_NOT_FOUND")
    if edit.get("focused") != "true":
        tap(edit)
    adb("shell", "input", "text", "vending")
    target = wait_for(STORE, "Google Play Store", "Play Store")
    if target.get("package") != HOST:
        raise Failed("FOREIGN_PICKER")
    tap(target)
    stage("cloning")
    # First check that the picker has actually closed. Newly cloned Play
    # Store may offer an explicit install of the missing services.
    until = time.monotonic() + 64
    accepted = False
    manager = os.environ.get("LAB_SETUP") == "manager"
    report("Setup · " + ("GMS Manager" if manager else "clone offer when available"))
    while time.monotonic() < until:
        nodes = snapshot()
        later = find(nodes, "Later", "Not now", "Don't allow", "Don’t allow")
        if not manager and find(nodes, "Google services") and find(nodes, "Install") and not accepted:
            stage("install-offer")
            tap(find(nodes, "Install"))
            accepted = True
        elif later:
            tap(later)
        elif find(nodes, "#spaceName") and find(nodes, "Google Play Store", "Play Store"):
            break
        else:
            time.sleep(0.6)
    else:
        raise Failed("CLONE_TILE_MISSING")
    if not accepted:
        stage("settings")
        tap(wait_for("More options"))
        tap(wait_for("Setting"))
        stage("services")
        for visit in range(2):
            tap(wait_for("GMS Manager"))
            wait_for("#authenticatorStatus")
            try:
                toggle = wait_for("#checkbox", "#retrySpaces", seconds=18)
                if key(toggle) == "retrySpaces":
                    report("GMS Manager · retrying an empty list once")
                    tap(toggle)
                    toggle = wait_for("#checkbox", seconds=18)
                break
            except Failed:
                if visit:
                    raise Failed("GMS_SPACE_ROW_MISSING") from None
                report("GMS Manager · list empty on first open, reopening once")
                adb("shell", "input", "keyevent", "BACK")
        if toggle.get("checked") != "true":
            tap(toggle)
            stage("install-confirmation")
            tap(wait_for("Done"))
        stage("authenticator")
        until = time.monotonic() + 70
        while time.monotonic() < until:
            nodes = snapshot()
            toggle = find(nodes, "#checkbox")
            if find(nodes, "Done") and find(nodes, "GMS Manager"):
                raise Failed("GMS_INSTALL_FAILED")
            if toggle and toggle.get("checked") == "true" and any(
                    "com.google" in n.get("text", "") or "পাওয়া গেছে" in n.get("text", "")
                    for n in nodes if key(n) == "authenticatorStatus"):
                break
            time.sleep(1)
        else:
            raise Failed("GMS_NOT_READY")
        adb("shell", "input", "keyevent", "BACK")
        wait_for("GMS Manager")
        adb("shell", "input", "keyevent", "BACK")
    else:
        stage("authenticator")
        until = time.monotonic() + 75
        while time.monotonic() < until:
            events = app_events(uid)
            if "GMS_REGISTERED" in events:
                break
            if "GMS_UNREGISTERED" in events:
                raise Failed("GMS_NOT_READY")
            time.sleep(1)
        else:
            raise Failed("GMS_INSTALL_TIMEOUT")
    setup_events = app_events(uid)
    report("Setup markers · " + (", ".join(sorted(setup_events)) or "none"))
    stage("home")
    tap(stable_store_tile())
    stage("cloned-play-store")
    tapped = False
    seen = False
    until = time.monotonic() + 95
    while time.monotonic() < until:
        nodes = snapshot()
        if tapped:
            attempt.screens.update(screen_markers(nodes))
        screen = login_result(nodes)
        if screen:
            return screen
        button = find(nodes, "Sign in", "Add account", "Add Account")
        if button and not tapped:
            if not clone_focused():
                raise Failed("HOST_STORE_OPENED")
            stage("sign-in")
            attempt.start(uid)
            tap(button)
            tapped = True
            # Slow starts must not consume the time needed by the sign-in flow.
            until = time.monotonic() + 95
        elif not seen and any("checking info" in t for n in nodes for t in labels(n)):
            seen = True
            stage("checking-info")
        time.sleep(0.7)
    return None


def clone_focused():
    return any(HOST in line for line in adb("shell", "dumpsys", "window").splitlines()
               if "mCurrentFocus" in line or "mFocusedApp" in line)


def screen_markers(nodes):
    words = " ".join(v for node in nodes for v in labels(node))
    markers = {name for name, term in {
        "CHECKING_INFO": "checking info", "RETRY": "try again", "OFFLINE": "offline",
        "NO_NETWORK": "network connection", "SIGN_IN": "sign in",
        "UPDATING": "updating", "UPDATE_REQUIRED": "update google play services",
        "EMAIL_LABEL": "email or phone", "HOME": "+ new space", "NOT_RESPONDING": "isn't responding",
        "VERIFY_DEVICE": "verify", "ERROR_PAGE": "something went wrong",
        "NETWORK": "network", "SERVERS": "servers", "WIFI": "wi-fi",
        "INTERNET": "internet", "CONNECTION": "connection", "SKIP": "skip",
        "REQUIRED": "required", "FAILED": "failed", "ERROR": "error",
        "UPDATE": "update", "CONTINUE": "continue", "NEXT": "next",
        "NOT_AVAILABLE": "unavailable", "CHECKING_UPDATES": "checking for updates",
        "SIGN_IN_ERROR": "sign-in failed", "CANT_SIGN_IN": "can’t sign in",
        "COULDNT": "couldn’t", "BLOCKED": "blocked", "UNSUPPORTED": "not supported",
        "TRY_LATER": "later", "SECURITY": "security", "BROWSER": "browser",
        "CERTIFICATION": "certified", "PLAY_SERVICES": "play services",
        "ACCOUNT": "account", "PHONE": "phone", "REVIEW": "review",
        "SPACE_UNAVAILABLE": "cannot check this space", "HOST_MISSING": "host is missing",
        "PACKAGE_ERROR": "apk error", "ABI_ERROR": "abi not supported",
        "PHONE_SETUP": "set up your phone", "USE_ANOTHER_DEVICE": "another device",
        "PHONE_SIGN_IN": "sign in with your phone", "QR_OPTION": "qr code",
        "EMAIL_OPTION": "use your email", "EMAIL_ENTRY": "enter your email",
        "USE_ACCOUNT": "use your google account", "CHOOSER": "choose an account",
        "ADD_ACCOUNT": "add account", "SIGN_IN_REQUIRED": "sign in to your google account",
        "FORGOT_EMAIL": "forgot email", "OTHER_OPTIONS": "other options",
        "RESTART": "restart", "LANGUAGE": "language", "VERIFY": "verification"
    }.items() if term in words}
    if any(n.get("class", "").endswith("EditText") for n in nodes):
        markers.add("INPUT")
    if any(n.get("class", "").endswith("WebView") for n in nodes):
        markers.add("WEB_VIEW")
    if not nodes:
        markers.add("NO_UI_DUMP")
    return markers


def visual_markers(ocr):
    """Only report coarse pre-login states. The visual check cannot pass a run."""
    words = " ".join(ocr.lower().split()).replace("’", "'")
    if any(s in words for s in ("something went wrong", "couldn't sign in",
                                 "can't sign in", "couldn't connect")):
        return "GOOGLE_ERROR_PAGE"
    if "email or phone" in words and "forgot email" in words:
        return "EMAIL_FORM_VISIBLE"
    if "checking info" in words:
        return "CHECKING_INFO"
    if any(s in words for s in ("check your connection", "you're offline", "no internet",
                                 "connection timed out", "network error", "try again")):
        return "CONNECTION_OR_RETRY"
    if "google play services" in words and "update" in words:
        return "SERVICE_UPDATE"
    if "sign in" in words and "google play" in words:
        return "STORE_SIGN_IN"
    return "UNCLASSIFIED"


def visual_check():
    # A WebView can be visible while UIAutomator returns an empty hierarchy.
    # One local frame on an account-free AVD, piped to offline OCR. Do not
    # log or retain the pixels or the recognized text.
    try:
        frame = subprocess.run(
            ["adb", "-s", "emulator-5554", "exec-out", "screencap", "-p"],
            timeout=8, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=True)
        ocr = subprocess.run(
            ["tesseract", "stdin", "stdout", "-l", "eng", "--psm", "11"],
            timeout=12, input=frame.stdout, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, check=True)
        return visual_markers(ocr.stdout.decode("utf8", "replace"))
    except (OSError, subprocess.SubprocessError):
        return "UNAVAILABLE"


def native_reference():
    # Compare with the system Store on this same fresh AVD. No account
    # or text is entered here. This result never contributes to a pass.
    adb("shell", "am", "force-stop", HOST)
    adb("logcat", "-c")
    seen = set()
    adb("shell", "monkey", "-p", STORE, "-c", "android.intent.category.LAUNCHER", "1")
    until = time.monotonic() + 72
    tapped = False
    while time.monotonic() < until:
        nodes = snapshot()
        screen = login_result(nodes)
        seen.update(screen_markers(nodes))
        if screen and not clone_focused():
            return screen
        button = find(nodes, "Sign in", "Add account")
        if button and not tapped and button.get("package") == STORE:
            tap(button)
            tapped = True
        time.sleep(0.6)
    report("System visual check · " + visual_check())
    report("System screen markers · " + (", ".join(sorted(seen)) or "none"))
    result = adb("shell", "pm", "list", "packages", "-U", "com.google.android.gms")
    uid = re.search(r"package:com\.google\.android\.gms uid:(\d+)\b", result)
    if uid:
        report("System service markers · " + (", ".join(sorted(app_events(uid.group(1)))) or "none"))
    return "NO_EMAIL_SCREEN" if tapped else "NATIVE_START_UNAVAILABLE"


SETTINGS = "com.android.settings"
PLAY_SERVICES = "com.google.android.gms"


def window_owner():
    for line in adb("shell", "dumpsys", "window").splitlines():
        if "mCurrentFocus=" in line:
            for pkg in (PLAY_SERVICES, SETTINGS):
                if " " + pkg + "/" in line:
                    return pkg
    return None


def settings_reference():
    """Open Android's public Add account UI on the disposable AVD. No credentials."""
    adb("shell", "am", "force-stop", HOST)
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    adb("logcat", "-c")
    started = adb("shell", "am", "start", "-W", "-a", "android.settings.ADD_ACCOUNT_SETTINGS",
                  "-p", SETTINGS, "--esa", "account_types", "com.google", timeout=25)
    if not re.search(r"(?m)^Status: ok\s*$", started) or "Error:" in started:
        return "SETTINGS_UNAVAILABLE"

    seen = set()
    picked = False
    entered = False
    result = "NO_EMAIL_SCREEN"
    until = time.monotonic() + 66
    while time.monotonic() < until:
        nodes = snapshot()
        owner = window_owner()
        if owner == PLAY_SERVICES:
            entered = True
            ui = [node for node in nodes if node.get("package") == PLAY_SERVICES]
            seen.update(screen_markers(ui))
            screen = login_result(ui)
            if screen:
                result = screen
                break
        elif owner == SETTINGS and not picked and not entered:
            # Some images still show the provider list after the type filter.
            provider = find(nodes, "Google")
            if (provider and provider.get("package") == SETTINGS
                    and provider.get("enabled") != "false" and find(nodes, "Add account")):
                tap(provider)
                picked = True
        time.sleep(0.7)
    report("Settings screen markers · " + (", ".join(sorted(seen)) or "none"))
    if not entered:
        return "GOOGLE_UI_UNCONFIRMED"
    packages = adb("shell", "pm", "list", "packages", "-U", PLAY_SERVICES)
    uid = re.search(r"package:com\.google\.android\.gms uid:(\d+)\b", packages)
    if uid:
        report("Settings service markers · " + (", ".join(sorted(app_events(uid.group(1)))) or "none"))
    if result == "NO_EMAIL_SCREEN" and window_owner() == PLAY_SERVICES:
        report("Settings visual check · " + visual_check())
    return result


def main():
    if (os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("LAB_RUNNER") != "github-hosted"
            or os.environ.get("ANDROID_SERIAL") != "emulator-5554"
            or adb("shell", "getprop", "ro.kernel.qemu").strip() != "1"):
        raise SystemExit("Only disposable GitHub-hosted emulators are supported.")
    network = adb("shell", "dumpsys", "connectivity")
    validated = any("NetworkAgentInfo" in line and "VALIDATED" in line for line in network.splitlines())
    report("Android network validation · " + ("observed" if validated else "not confirmed"))
    identity = adb("shell", "pm", "list", "packages", "-U", HOST)
    uid_match = re.search(r"package:com\.twinspace\.cloner uid:(\d+)\b", identity)
    if not uid_match:
        raise SystemExit("Unable to identify the installed TwinSpace UID.")
    uid = uid_match.group(1)
    attempt = SignInAttempt()
    try:
        screen = play_store(uid, attempt)
    except Failed as problem:
        screen = str(problem)
    latest = app_events(uid)
    if attempt.before is not None:
        report("After request · " + (", ".join(sorted(latest)) or "none"))
        report("Screens after request · " + (", ".join(sorted(attempt.screens)) or "none"))
        report("Sign-in phase · " + outcome(screen, latest, clone_focused()))
    events = attempt.combined(latest)
    result = outcome(screen, events, clone_focused())
    report("Observed · " + (", ".join(sorted(events)) or "no known log markers"))
    report("Result · " + result)
    if result != "EMAIL_SCREEN":
        report_crashes(uid, "After request" if attempt.before is not None else "Setup")
        if STAGE in ("cloned-play-store", "sign-in", "checking-info"):
            report("Clone visual check · " + visual_check())
        report("Last clone screen · " + (", ".join(sorted(screen_markers(LAST))) or "none"))
        # Only non-personal UI control IDs, never field contents or raw logs.
        ids = {key(n) for n in LAST if n.get("package") in (HOST, "android")
               and re.fullmatch(r"[A-Za-z_]{1,44}", key(n))}
        report("Visible controls · " + (", ".join(sorted(ids)[:30]) or "none"))
        for control in ("authenticatorStatus", "recyclerView", "spaceGrid"):
            node = find(LAST, "#" + control)
            if node and re.fullmatch(r"[0-9,\[\]]+", node.get("bounds", "")):
                report(control + " bounds · " + node["bounds"])
        try:
            report("System Store reference · " + native_reference())
        except Failed:
            report("System Store reference · UNAVAILABLE")
        try:
            report("Android Add account reference · " + settings_reference())
        except Failed:
            report("Android Add account reference · UNAVAILABLE")
        return 1
    report("Stopped before entering an account. Login and password verification were not tested.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
