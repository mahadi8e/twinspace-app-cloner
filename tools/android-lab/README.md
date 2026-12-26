# TwinSpace Android lab

[Open the Android lab](https://github.com/mahadi8e/twinspace-app-cloner/actions/workflows/android-lab.yml) to check the signed release after a change to `main`. Each successful release build tests both setup routes in separate clean Android 16 emulators. A lab-only change reuses the last successful build when the app sources match. Lab-only pushes exercise the manual GMS Manager route. To repeat an older run, choose **Run workflow** on `main` and enter the **build** run ID. Choose **offer** or **manager** for the setup route. The signed release artifact must still be available.

## What the test checks

1. Verify the release package and signing certificate. Boot a fresh Google Play image and check for Play Store, Play services, Google Services Framework and ARM64 support.
2. Install TwinSpace, clone Google Play Store through **System Apps**, and set up its dependencies inside the new Space. The test uses the install offer or **Setting → GMS Manager**. It declines unrelated prompts.
3. Open the cloned Store and tap **Sign in**. A pass requires the email field, a TwinSpace account request and a TwinSpace foreground window. A recognized crash, check-in failure or missing signing metadata blocks a pass.
4. On failure, compare with the system Play Store, then use Android Settings → Add account filtered to Google on the same empty emulator. The Settings check only counts a form in a foreground Play services window. It stops before any account data is entered. Both references run outside the Space and cannot make a clone failure pass.

The test stops before entering an account. The only text typed is the package search term `vending` in the TwinSpace picker. If the field is missing, the lab can classify one screen locally with Tesseract on the empty emulator. This offline check reports only a fixed label, such as `EMAIL_FORM_VISIBLE` or `GOOGLE_ERROR_PAGE`. It cannot pass a run. The runner discards its virtual device. No UI dumps, screenshots or raw logcat are published. The workflow has read-only repository access and uses an already signed artifact.

## Reading a failed run

Open the run summary and follow the build link to identify the APK under test. Check the last **Stage**, the observed markers and the **Result** together. Compare **Before request** with **After request** to distinguish an earlier startup crash from a sign-in failure. Crash categories are grouped by exception. The lab reports known Android method and permission names, native loader error categories and any verifiable TwinSpace source locations. A listed permission describes an error and does not mean the app should request it. Only a new account request after the tap can confirm the sign-in path. An unrelated startup crash still fails the overall stability check. Individual markers can have multiple causes.

| Result | What to check next |
| --- | --- |
| `CLONE_TILE_MISSING` | The app picker, install result and Space creation |
| `GMS_SPACE_ROW_MISSING` | Space enumeration and the GMS Manager list |
| `GMS_NOT_READY` or `AUTHENTICATOR_MISSING` | Availability of services in this Space before launching the Store |
| `AUTHENTICATOR_CALLED` and `AUTHENTICATOR_RETURNED` | The account service made a request and received an activity intent. |
| `ACCOUNT_UI_RESOLVED` or `ACCOUNT_UI_REJECTED` | TwinSpace could or could not resolve the returned activity in the Space. Resolution alone cannot confirm that the screen opened. |
| `ACCOUNT_ERROR` | Whether the account request reached an authenticator |
| `CHECKIN_TIMEOUT` | Compare the native control with the cloned Store and check for preceding errors |
| `SIGNATURE_REGRESSION` | Check the original packages and the returned package metadata |
| `CLONE_NOT_CONFIRMED` | The email field appeared but the clone could not be confirmed |
| `EMAIL_SCREEN` | Only the pre-login screen was verified |

This lab does not certify the clone, complete login or test purchases. An ARM64 phone can behave differently from the emulator. A failed run stays visible. Review the evidence, change the implicated code and compare the next run with the same test.

## Fast local checks

Run from the repository root with Python 3 and a JDK 17 or later.

```sh
python3 -B -m unittest discover -s tools/android-lab -v
```

The tests compile the real GMS setup logic with an in-memory Space service. They cover partial installs, missing host dependencies, retries, isolation and preservation of existing apps. A simulated Binder exercises service death, delayed callbacks, cache invalidation and retry timing against the real service manager client. The screen tests use synthetic labels and log fragments. Only the GitHub-hosted job starts an emulator.
