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
    "SIGNATURE_MISSING": r"com.android.vending has null signatures",
    "SIGNATURE_INVALID": r"Google Play Store, but its signature is invalid",
    "SERVICE_INVALID": r"statusCode=SERVICE_INVALID\b",
    "UNTRUSTED_LAUNCHER": r"untrusted launcher: com\.twinspace\.cloner",
    "AUTHENTICATOR_MISSING": r"NO AUTHENTICATOR type=com.google",
    "ACCOUNT_REQUEST": r"TS_ACCT.*addAccount type=com.google",
    "AUTHENTICATOR_RETURNED": r"onResult KEY_INTENT type=com.google",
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
    for name in ("APP_CRASH", "NATIVE_CRASH", "CHECKIN_TIMEOUT", "PRE_ADD_ERROR",
                 "CHECKIN_FAILED", "ACCOUNT_ERROR", "AUTHENTICATOR_MISSING"):
        if name in events:
            return name
    if screen == "EMAIL_SCREEN":
        if not in_clone or "ACCOUNT_REQUEST" not in events:
            return "CLONE_NOT_CONFIRMED"
        if events & {"SIGNATURE_MISSING", "SIGNATURE_INVALID"}:
            return "SIGNATURE_REGRESSION"
        return "EMAIL_SCREEN"
    return screen or "NO_EMAIL_SCREEN"


def play_store():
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
    wait_for("Google Play Store", "Play Store", seconds=58)
    tap(wait_for("More options"))
    tap(wait_for("Setting"))
    stage("services")
    tap(wait_for("GMS Manager"))
    toggle = wait_for("#checkbox")
    if toggle.get("checked") != "true":
        tap(toggle)
        tap(wait_for("Done"))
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
    stage("home")
    tile = wait_for("Google Play Store", "Play Store")
    if tile.get("package") != HOST:
        raise Failed("FOREIGN_PLAY_STORE_ICON")
    tap(tile)
    stage("cloned-play-store")
    tapped = False
    seen = False
    until = time.monotonic() + 95
    while time.monotonic() < until:
        nodes = snapshot()
        screen = login_result(nodes)
        if screen:
            return screen
        button = find(nodes, "Sign in", "Add account", "Add Account")
        if button and not tapped:
            if not clone_focused():
                raise Failed("HOST_STORE_OPENED")
            stage("sign-in")
            tap(button)
            tapped = True
        elif not seen and any("checking info" in t for n in nodes for t in labels(n)):
            seen = True
            stage("checking-info")
        time.sleep(0.7)
    return None


def clone_focused():
    return any(HOST in line for line in adb("shell", "dumpsys", "window").splitlines()
               if "mCurrentFocus" in line or "mFocusedApp" in line)


def main():
    if (os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("LAB_RUNNER") != "github-hosted"
            or os.environ.get("ANDROID_SERIAL") != "emulator-5554"
            or adb("shell", "getprop", "ro.kernel.qemu").strip() != "1"):
        raise SystemExit("Only disposable GitHub-hosted emulators are supported.")
    try:
        screen = play_store()
    except Failed as problem:
        screen = str(problem)
    events = signals(adb("logcat", "-b", "main", "-b", "crash", "-d", "-v", "brief"))
    result = outcome(screen, events, clone_focused())
    report("Observed · " + (", ".join(sorted(events)) or "no known log markers"))
    report("Result · " + result)
    if result != "EMAIL_SCREEN":
        # Only non-personal UI control IDs, never field contents or raw logs.
        ids = {key(n) for n in LAST if n.get("package") in (HOST, "android")
               and re.fullmatch(r"[A-Za-z_]{1,44}", key(n))}
        report("Visible controls · " + (", ".join(sorted(ids)[:30]) or "none"))
        return 1
    report("Stopped before entering an account. Login and password verification were not tested.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
