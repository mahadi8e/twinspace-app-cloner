"""Account-free control tests with simulated Android Settings and Play services screens."""
import unittest
from unittest.mock import patch
import play_store as lab


class AccountReference(unittest.TestCase):
    def test_intent_is_a_milestone_only(self):
        events = lab.signals("TS_ACCT: IAccountAuthenticator.addAccount type=com.google\n"
                             "TS_ACCT: onResult KEY_INTENT type=com.google\n"
                             "TS_ACCT: onResult checkKeyIntent OK type=com.google")
        self.assertTrue({"AUTHENTICATOR_CALLED", "AUTHENTICATOR_RETURNED",
                         "ACCOUNT_UI_RESOLVED"} <= events)
        self.assertEqual(lab.outcome(None, events, True), "NO_EMAIL_SCREEN")
        rejected = lab.signals("TS_ACCT: onResult checkKeyIntent FAILED type=com.google")
        self.assertEqual(lab.outcome("EMAIL_SCREEN", events | rejected, True), "ACCOUNT_UI_REJECTED")
        attempt = lab.SignInAttempt()
        attempt.before = events | rejected
        self.assertFalse(attempt.combined(set()))

    def run_reference(self, owner=lab.PLAY_SERVICES, status="Status: ok", picker=False):
        def reply(*args, **kwargs):
            if args[:3] == ("shell", "am", "start"):
                self.assertIn("android.settings.ADD_ACCOUNT_SETTINGS", args)
                self.assertEqual(args[-5:], ("-p", lab.SETTINGS, "--esa", "account_types", "com.google"))
                return status
            if args[:3] == ("shell", "dumpsys", "window"):
                return "mCurrentFocus=Window{abc u0 " + next(windows) + "/.Screen}"
            return ""

        screens = [[{"package": lab.PLAY_SERVICES, "class": "android.widget.EditText",
                     "text": "Email or phone"}, {"text": "hidden@example.invalid"}]]
        owners = [owner]
        if picker:
            screens.insert(0, [{"package": lab.SETTINGS, "text": "Add account"},
                               {"package": lab.SETTINGS, "text": "Google", "bounds": "[1,3][5,7]"}])
            owners.insert(0, lab.SETTINGS)
        windows = iter(owners)
        with patch.object(lab, "adb", side_effect=reply) as adb, patch.object(lab, "report") as report, \
             patch.object(lab, "snapshot", side_effect=screens), patch.object(lab.time, "sleep"), \
             patch.object(lab.time, "monotonic", side_effect=[0]+[1]*len(screens)+[100]):
            result = lab.settings_reference()
        self.assertNotIn("hidden@example.invalid", str(report.call_args_list))
        actions = [call.args[2:] for call in adb.call_args_list if call.args[:2] == ("shell", "input")]
        self.assertEqual(actions, [("keyevent", "KEYCODE_HOME")] +
                         ([("tap", "3", "5")] if picker else []))
        return result

    def test_settings_foreground(self):
        self.assertEqual(self.run_reference(), "EMAIL_SCREEN")
        self.assertEqual(self.run_reference(picker=True), "EMAIL_SCREEN")

    def test_unrelated_foreground_and_launch_failure(self):
        self.assertEqual(self.run_reference(owner=lab.HOST), "GOOGLE_UI_UNCONFIRMED")
        self.assertEqual(self.run_reference(owner=lab.PLAY_SERVICES + ".other"), "GOOGLE_UI_UNCONFIRMED")
        self.assertEqual(self.run_reference(status="Error: unavailable"), "SETTINGS_UNAVAILABLE")
