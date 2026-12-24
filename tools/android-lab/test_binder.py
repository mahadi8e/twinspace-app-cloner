"""Exercise the production service cache with deterministic Android Binder fakes."""
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path

CORE = "top.niunaijun.blackbox"
ROOT = Path(__file__).resolve().parents[2]
MANAGER = ROOT / "Bcore/src/main/java" / CORE.replace(".", "/") / "fake/frameworks/BlackManager.java"
SOURCES = {
    "android.os.IInterface": "public interface IInterface { IBinder asBinder(); }",
    "android.os.SystemClock": """
        public class SystemClock {
            public static long now = 1000000;
            public static long elapsedRealtime() { return now; }
        }
    """,
    "android.os.IBinder": """
        public interface IBinder {
            interface DeathRecipient { void binderDied(); }
            boolean isBinderAlive();
            boolean pingBinder();
            void linkToDeath(DeathRecipient listener, int flags);
            boolean unlinkToDeath(DeathRecipient listener, int flags);
        }
    """,
    "android.util.Log": """
        public class Log {
            public static void w(String tag, String message, Throwable... t) {}
            public static void d(String tag, String message) {}
            public static void e(String tag, String message, Throwable... t) {}
        }
    """,
    CORE + ".BlackBoxCore": """
        public class BlackBoxCore {
            private static final BlackBoxCore instance = new BlackBoxCore();
            public static BlackBoxCore get() { return instance; }
            public android.os.IBinder next;
            public int requests;
            public android.os.IBinder getService(String name) { requests++; return next; }
        }
    """,
    CORE + ".utils.Reflector": """
        public class Reflector {
            public static Reflector on(String name) { return new Reflector(); }
            public Reflector method(String name, Class<?> type) { return this; }
            @SuppressWarnings("unchecked")
            public <T> T call(Object arg) { return (T) arg; }
        }
    """,
    CORE + ".BinderChecks": """
        import android.os.IBinder;
        import android.os.IInterface;
        import top.niunaijun.blackbox.fake.frameworks.BlackManager;

        public class BinderChecks {
            static class Service implements IInterface, IBinder {
                boolean alive = true;
                DeathRecipient callback;
                public IBinder asBinder() { return this; }
                public boolean isBinderAlive() { return alive; }
                public boolean pingBinder() { return alive; }
                public void linkToDeath(DeathRecipient cb, int flags) { callback = cb; }
                public boolean unlinkToDeath(DeathRecipient cb, int flags) {
                    if (callback != cb) return false;
                    callback = null;
                    return true;
                }
            }
            static class Manager extends BlackManager<Service> {
                protected String getServiceName() { return "test"; }
            }

            public static void main(String[] args) throws Exception {
                BlackBoxCore core = BlackBoxCore.get();
                Manager m = new Manager();
                Service initial = new Service(), replacement = new Service();
                core.next = initial;
                assert m.getService() == initial && m.isServiceHealthy();
                assert m.getService() == initial && core.requests == 1;
                IBinder.DeathRecipient delayed = initial.callback;
                switch (args[0]) {
                    case "stale":
                        m.clearServiceCache();
                        assert initial.callback == null;
                        core.next = replacement;
                        assert m.getService() == replacement;
                        initial.alive = false;
                        delayed.binderDied();
                        assert m.isServiceHealthy() : "old callback cleared the replacement";
                        assert m.getService() == replacement && core.requests == 2;
                        break;
                    case "dead":
                        initial.alive = false;
                        core.next = replacement;
                        assert m.getService() == replacement : "dead connection returned to client";
                        break;
                    case "refresh":
                        m.clearServiceCache();
                        core.next = replacement;
                        assert m.getService() == replacement : "cache clear prevented immediate refresh";
                        break;
                    case "unavailable":
                        initial.alive = false;
                        delayed.binderDied();
                        core.next = null;
                        assert m.getService() == null && !m.isServiceHealthy();
                        assert m.getService() == null && core.requests == 2 : "retry storm";
                        android.os.SystemClock.now += BlackManager.RETRY_TIMEOUT_MS;
                        core.next = replacement;
                        assert m.getService() == replacement && core.requests == 3 : "never recovered";
                        break;
                    case "duringRegistration":
                        m.clearServiceCache();
                        core.next = new Service() {
                            public void linkToDeath(DeathRecipient cb, int flags) {
                                cb.binderDied();
                            }
                        };
                        assert m.getService() == null && !m.isServiceHealthy();
                        break;
                    case "unresponsive":
                        initial.alive = false;
                        core.next = new Service() {
                            public boolean pingBinder() { return false; }
                        };
                        assert m.getService() == null && !m.isServiceHealthy();
                        break;
                    default: throw new AssertionError();
                }
            }
        }
    """,
}


class BinderCache(unittest.TestCase):
    def test_service_reconnection(self):
        with tempfile.TemporaryDirectory() as temp:
            files = [MANAGER]
            for name, body in SOURCES.items():
                package, _, cls = name.rpartition(".")
                path = Path(temp) / (cls + ".java")
                path.write_text(f"package {package};\n" + textwrap.dedent(body), encoding="utf8")
                files.append(path)
            subprocess.run(["java", "--module", "jdk.compiler/com.sun.tools.javac.Main",
                            "-d", temp, *files], check=True)
            for scenario in ("stale", "dead", "refresh", "unavailable",
                             "duringRegistration", "unresponsive"):
                with self.subTest(scenario=scenario):
                    subprocess.run(["java", "-ea", "-cp", temp, CORE + ".BinderChecks", scenario],
                                   check=True, timeout=15)
