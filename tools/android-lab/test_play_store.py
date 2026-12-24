import unittest
from play_store import login_result, signals, outcome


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
