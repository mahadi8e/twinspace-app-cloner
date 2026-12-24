import unittest
from unittest.mock import patch
from play_store import Failed, SignInAttempt, crash_groups, security_sites, stable_store_tile, HOST
from play_store import login_result, signals, outcome, screen_markers, visual_markers, crash_markers


class AccountFlow(unittest.TestCase):
    def test_original_failure(self):
        log = """TS_ACCT: addAccount type=com.google
        Google Play Store, but its signature is invalid.
        PSR: Package com.android.vending has null signatures
        ConnectionResult{statusCode=SERVICE_INVALID}
        [CheckinHelper] Checkin timed out
        [AddAccount, PreAddAccountActivity] result=RESULT_ERROR, checkinResult=false"""
        seen = signals(log)
        self.assertTrue({"SIGNATURE_INVALID", "SIGNATURE_MISSING", "SERVICE_INVALID",
                         "CHECKIN_TIMEOUT", "PRE_ADD_ERROR", "CHECKIN_FAILED"} <= seen)
        self.assertEqual(outcome("GOOGLE_ERROR_PAGE", seen, True), "CHECKIN_TIMEOUT")

    def test_sign_in_button_is_not_success(self):
        self.assertIsNone(login_result([{"text": "Sign in"}]))
        self.assertEqual(outcome(None, {"ACCOUNT_REQUEST"}, True), "NO_EMAIL_SCREEN")

    def test_account_screen_must_belong_to_the_clone(self):
        fields = [{"class": "android.widget.EditText", "text": "Email or phone"}]
        screen = login_result(fields)
        self.assertEqual(screen, "EMAIL_SCREEN")
        self.assertEqual(outcome(screen, {"ACCOUNT_REQUEST"}, True), "EMAIL_SCREEN")
        self.assertEqual(outcome(screen, set(), True), "CLONE_NOT_CONFIRMED")
        self.assertEqual(outcome(screen, {"ACCOUNT_REQUEST"}, False), "CLONE_NOT_CONFIRMED")

    def test_failure_has_priority(self):
        self.assertEqual(login_result([{"text": "Something went wrong"}]), "GOOGLE_ERROR_PAGE")
        self.assertEqual(outcome("EMAIL_SCREEN", {"SIGNATURE_INVALID", "ACCOUNT_REQUEST"}, True),
                         "SIGNATURE_REGRESSION")
        self.assertEqual(outcome(None, signals("FATAL EXCEPTION: main\nProcess: com.twinspace.cloner:p2"), True),
                         "APP_CRASH")

    def test_only_fixed_labels_leave_the_log_parser(self):
        self.assertEqual(signals("TS_ACCT: addAccount type=com.google secret.example@invalid"),
                         {"ACCOUNT_REQUEST"})
        self.assertEqual(signals("WindowOnBackDispatcher: cancel\nParcel: warning"), set())

    def test_missing_authenticator_precedes_generic_account_error(self):
        events = signals("TS_ACCT: bindToAuthenticator NO AUTHENTICATOR type=com.google\n"
                         "TS_ACCT: Session.onError type=com.google")
        self.assertEqual(outcome(None, events, True), "AUTHENTICATOR_MISSING")

    def test_setup_and_authentication_are_separate(self):
        progress = signals("AppsRepository: getVmInstallList: userId=0, total users=1\n"
                           "TS_ACCT: GmsCore self-check: com.google authenticator FOUND")
        self.assertEqual(progress, {"SPACE_PRESENT", "GMS_REGISTERED"})
        self.assertEqual(outcome(None, progress, True), "NO_EMAIL_SCREEN")
        self.assertEqual(outcome("EMAIL_SCREEN", progress, True), "CLONE_NOT_CONFIRMED")

    def test_unavailable_space_diagnostics(self):
        events = signals("GmsRepository: getGmsInstalledList: no users found after 3 attempts\n"
                         "UserManager service is null, returning empty list")
        self.assertEqual(events, {"NO_SPACES", "SPACE_SERVICE_ERROR"})
        self.assertEqual(outcome("GMS_SPACE_ROW_MISSING", events, True), "GMS_SPACE_ROW_MISSING")

    def test_only_screen_categories_are_reported(self):
        nodes = [{"text": "Checking info…"}, {"text": "private@example.invalid"},
                 {"class": "android.widget.EditText", "text": "12345"}]
        self.assertEqual(screen_markers(nodes), {"CHECKING_INFO", "INPUT"})
        self.assertEqual(screen_markers([]), {"NO_UI_DUMP"})

    def test_visual_fallback_only_reports_categories(self):
        self.assertEqual(visual_markers("Email or phone\nForgot email?"), "EMAIL_FORM_VISIBLE")
        self.assertEqual(visual_markers("Something went wrong. email or phone. Forgot email?"),
                         "GOOGLE_ERROR_PAGE")
        self.assertEqual(visual_markers("private@example.invalid"), "UNCLASSIFIED")
        self.assertEqual(outcome(None, {"ACCOUNT_REQUEST", "EMAIL_FORM_VISIBLE"}, True),
                         "NO_EMAIL_SCREEN")

    def test_crash_report_omits_arbitrary_arguments(self):
        sample = """FATAL EXCEPTION: main
            Process: com.google.android.gms:background, PID: 42
            java.lang.RuntimeException: Unable to create service xxx
            Caused by: java.lang.SecurityException: Permission denial private@example.invalid
            at top.niunaijun.blackbox.Example.run(Example.java:88)"""
        self.assertEqual(crash_markers(sample),
                         {"ANDROID_RUNTIME", "PROCESS_SERVICES", "SERVICE_START",
                          "SECURITY_EXCEPTION", "PERMISSION_DENIAL", "APP_FRAME"})

    def test_before_request_cannot_supply_a_new_account_request(self):
        attempt = SignInAttempt()
        self.assertEqual(attempt.combined({"ACCOUNT_REQUEST"}), {"ACCOUNT_REQUEST"})
        attempt.before = {"ACCOUNT_REQUEST", "AUTHENTICATOR_RETURNED", "GMS_REGISTERED"}
        self.assertEqual(attempt.combined(set()), {"GMS_REGISTERED"})
        self.assertEqual(outcome("EMAIL_SCREEN", attempt.combined(set()), True), "CLONE_NOT_CONFIRMED")
        self.assertEqual(outcome("EMAIL_SCREEN", attempt.combined({"ACCOUNT_REQUEST"}), True),
                         "EMAIL_SCREEN")
        attempt.before.add("APP_PROCESS_ERROR")
        self.assertEqual(outcome("EMAIL_SCREEN", attempt.combined({"ACCOUNT_REQUEST"}), True),
                         "APP_PROCESS_ERROR")

    def test_each_runtime_failure_has_its_own_categories(self):
        log = """E/AndroidRuntime: FATAL EXCEPTION: main
            Process: com.android.vending
            SecurityException: REORDER_TASKS
            E/AndroidRuntime: FATAL EXCEPTION: main
            Process: com.google.android.gms
            SecurityException: QUERY_ADVANCED_PROTECTION_MODE private@example.invalid"""
        groups = crash_groups(log)
        self.assertEqual(len(groups), 2)
        for group in groups:
            self.assertIn("SECURITY_EXCEPTION", group)
            self.assertEqual("PROCESS_STORE" in group, "TASK_REORDER" in group)
            self.assertEqual("PROCESS_SERVICES" in group, "PROTECTION_QUERY" in group)
            self.assertNotIn("private@example.invalid", str(group))

    def test_phase_boundary_keeps_repeated_errors(self):
        attempt = SignInAttempt()
        with patch("play_store.report"), patch("play_store.adb") as adb:
            adb.side_effect = ["FATAL EXCEPTION: main", "", ""]
            attempt.start("10001")
            adb.assert_called_with("logcat", "-b", "main", "-b", "crash", "-c")
        self.assertEqual(attempt.before, {"APP_PROCESS_ERROR"})
        self.assertEqual(attempt.combined({"ACCOUNT_REQUEST", "APP_PROCESS_ERROR"}),
                         {"ACCOUNT_REQUEST", "APP_PROCESS_ERROR"})

    def test_security_sites_exclude_untrusted_text_and_outer_frames(self):
        block = """at android.os.UserManager.getUserInfo(UserManager.java:15)
        Caused by: java.lang.SecurityException: Package private@example.invalid and UID 999
          at android.os.Parcel.createExceptionOrNull(Parcel.java:300)
          at android.app.IActivityTaskManager$Stub$Proxy.startActivity(Unknown Source)
          at top.niunaijun.blackbox.core.GmsCore.installGApps(GmsCore.java:70)
          at top.niunaijun.blackbox.core.Foreign.test(Secrets.java:10)"""
        self.assertEqual(security_sites(block), {"API_START", "API_ACTIVITY",
            "DENIAL_PACKAGE", "DENIAL_UID", "SOURCE_GmsCore.java_70", "THROWN_BY_ANDROID"})

    def test_non_security_error_cannot_supply_a_security_site(self):
        self.assertFalse(security_sites("at android.app.ActivityManager.checkUidPermission(a:5)"))

    def test_user_api_classification_only_reports_known_names(self):
        block = """java.lang.SecurityException: needs MANAGE_USERS or
            private@example.invalid android.permission.PRIVATE_DATA
            at android.os.IUserManager$Stub$Proxy.getUserInfo(IUserManager.java:123)
            at android.os.UserManager.untrustedValue(UserManager.java:172)"""
        self.assertEqual(security_sites(block), {"PERMISSION_MANAGE_USERS",
            "CALL_getUserInfo", "API_USER", "THROWN_BY_ANDROID"})

    def test_native_failure_does_not_disclose_file_paths(self):
        sample = 'UnsatisfiedLinkError: dlopen failed: library "/data/private/libother.so" not found'
        self.assertEqual(crash_markers(sample), {"LINK_ERROR", "MISSING_LIBRARY"})

    def test_refresh_moves_store_before_tap(self):
        def screen(bounds, package=HOST):
            return [{"resource-id": "spaceName"},
                    {"text": "Play Store", "bounds": bounds, "package": package}]
        first, last = screen("[0,0][20,20]"), screen("[20,0][40,20]")
        with patch("play_store.time.sleep"), patch("play_store.snapshot",
                side_effect=[first, [], last, last]) as snap:
            self.assertEqual(stable_store_tile(), last[1])
            self.assertEqual(snap.call_count, 4)
        with patch("play_store.snapshot", return_value=screen("[0,0][20,20]", "other")):
            with self.assertRaisesRegex(Failed, "FOREIGN_PLAY_STORE_ICON"):
                stable_store_tile()

    def test_dispatch_failure_blocks_false_success(self):
        events = signals("Activity dispatch unavailable")
        self.assertEqual(outcome("EMAIL_SCREEN", events | {"ACCOUNT_REQUEST"}, True), "DISPATCH_FAILED")
