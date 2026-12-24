package top.niunaijun.blackbox;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static top.niunaijun.blackbox.core.GmsCore.*;

/** Exercise every subset of the three required packages in Space 2. */
public final class ServiceChecks {
    private static int checks;

    private static void check(boolean passed, String description) {
        checks++;
        if (!passed) throw new AssertionError(description);
    }

    public static void main(String[] args) {
        Set<String> state = BlackBoxCore.get().state;
        List<String> packages = List.of(VENDING_PKG, GMS_PKG, GSF_PKG);
        String independent = "com.google.android.play.games";
        for (int mask = 0; mask < 8; mask++) {
            Set<String> before = new HashSet<>();
            before.add(independent);
            for (int i = 0; i < 3; i++) {
                if ((mask & (1 << i)) != 0) before.add(packages.get(i));
            }
            state.clear();
            state.addAll(before);
            check(isInstalledGoogleService(2) == (mask == 7), "readiness for subset " + mask);
            check(!isInstalledGoogleService(3), "cross-Space status");

            for (String pkg : packages) {
                if (before.contains(pkg)) continue;
                for (boolean hostMissing : new boolean[]{false, true}) {
                    state.clear();
                    state.addAll(before);
                    BlackBoxCore.fail = hostMissing ? null : pkg;
                    BlackBoxCore.missing = hostMissing ? pkg : null;
                    check(!installGApps(2).success, "failure must reach the UI");
                    check(state.containsAll(before), "existing clones must survive " + pkg);
                    if (hostMissing) check(state.equals(before), "preflight before changes");
                    BlackBoxCore.fail = BlackBoxCore.missing = null;
                    check(installGApps(2).success && state.containsAll(packages), "retry " + pkg);
                }
            }
            state.clear();
            state.addAll(before);
            check(installGApps(2).success && state.containsAll(packages)
                    && state.contains(independent) && state.size() == 4, "optional login");
            check(installGApps(2).success && state.size() == 4, "repeat install");
            check(uninstallGApps(2) && state.equals(Set.of(independent)), "managed packages only");
        }
        BlackBoxCore.reads = 0;
        BlackBoxCore.service = 2;
        state.add(VENDING_PKG);
        check(installGApps(2).success && state.containsAll(packages), "recover missing binder");
        check(BlackBoxCore.reads == 2, "single retry");
        for (int unavailable : new int[]{-1, 0}) {
            state.addAll(packages);
            BlackBoxCore.service = unavailable;
            check(!isInstalledGoogleService(2), "no host fallback");
            check(!installGApps(2).success, "report service failure during install");
            check(!uninstallGApps(2), "report service failure during removal");
            check(state.containsAll(packages), "preserve data when Space is unavailable");
        }
        System.out.println("Service setup checks passed · " + checks);
    }
}
