"""Compile the actual GmsCore against an in-memory Space and a tiny Android API."""
from pathlib import Path
import subprocess
import tempfile
import textwrap
import unittest

ROOT = Path(__file__).resolve().parents[2]
CORE = "top.niunaijun.blackbox"
SOURCE = ROOT / "Bcore/src/main/java" / CORE.replace(".", "/") / "core/GmsCore.java"

# No emulator, real packages, accounts or network calls in this test.
STUBS = {
    CORE + ".fake.frameworks.BlackManager": """
        public class BlackManager { public static final long RETRY_TIMEOUT_MS = 1; }
    """,
    "android.os.Looper": """
        public class Looper {
            public static Looper myLooper() { return null; }
            public static Looper getMainLooper() { return new Looper(); }
        }
    """,
    "android.os.RemoteException": "public class RemoteException extends Exception {}",
    "android.accounts.AuthenticatorDescription": """
        public class AuthenticatorDescription { public String type; }
    """,
    "android.util.Log": """
        public class Log {
            public static int d(String tag, String text) { return 0; }
            public static int w(String tag, String text) { return 0; }
            public static int e(String tag, String text) { return 0; }
        }
    """,
    "android.content.pm.PackageManager": """
        import top.niunaijun.blackbox.BlackBoxCore;
        public class PackageManager {
            public static class NameNotFoundException extends Exception {}
            public Object getApplicationInfo(String name, int flags) throws NameNotFoundException {
                if (name.endsWith(".login") || name.equals(BlackBoxCore.missing))
                    throw new NameNotFoundException();
                return null;
            }
            public Object getPackageInfo(String name, int flags) throws NameNotFoundException {
                return getApplicationInfo(name, flags);
            }
        }
    """,
    CORE + ".core.system.pm.IBPackageManagerService": """
        public interface IBPackageManagerService {
            boolean isInstalled(String pkg, int id) throws android.os.RemoteException;
        }
    """,
    CORE + ".fake.frameworks.BAccountManager": """
        public class BAccountManager {
            public static BAccountManager get() { return new BAccountManager(); }
            public android.accounts.AuthenticatorDescription[] getAuthenticatorTypes() { return null; }
        }
    """,
    CORE + ".entity.pm.InstallResult": """
        public class InstallResult {
            public boolean success = true;
            public InstallResult installError(String msg) { success = false; return this; }
            public InstallResult installError(String pkg, String msg) { return installError(msg); }
        }
    """,
    CORE + ".BlackBoxCore": """
        import java.util.HashSet;
        import java.util.Set;
        import android.content.pm.PackageManager;
        import top.niunaijun.blackbox.core.system.pm.IBPackageManagerService;
        import top.niunaijun.blackbox.entity.pm.InstallResult;

        public class BlackBoxCore {
            private static final BlackBoxCore instance = new BlackBoxCore();
            public static BlackBoxCore get() { return instance; }
            public static BlackBoxCore getContext() { return instance; }
            public static BlackBoxCore getBPackageManager() { return instance; }
            public static PackageManager getPackageManager() { return new PackageManager(); }

            public static String fail, missing;
            public static int service = 1, reads = 0;
            public final Set<String> state = new HashSet<>();

            public IBPackageManagerService getServiceWithFallback() {
                reads++;
                if (service == 0 || (service == 2 && reads == 1)) return null;
                return (pkg, id) -> {
                    if (service < 0) throw new android.os.RemoteException();
                    return id == 2 && state.contains(pkg);
                };
            }
            public void uninstallPackageAsUser(String name, int id) {
                if (id != 2) throw new AssertionError("wrong Space");
                state.remove(name);
            }
            public InstallResult installPackageAsUser(String name, int id) {
                if (id != 2 || state.contains(name)) throw new AssertionError("unnecessary install");
                if (name.equals(fail)) return new InstallResult().installError("test failure");
                state.add(name);
                return new InstallResult();
            }
        }
    """,
}


class GoogleServices(unittest.TestCase):
    def test_install_and_repair(self):
        with tempfile.TemporaryDirectory() as temp:
            files = [SOURCE, Path(__file__).with_name("ServiceChecks.java")]
            for name, body in STUBS.items():
                package, _, cls = name.rpartition(".")
                source = Path(temp) / (cls + ".java")
                source.write_text(f"package {package};\n" + textwrap.dedent(body), encoding="utf8")
                files.append(source)
            subprocess.run(["java", "--module", "jdk.compiler/com.sun.tools.javac.Main",
                            "-d", temp, *files], check=True)
            subprocess.run(["java", "-cp", temp, CORE + ".ServiceChecks"], check=True)
