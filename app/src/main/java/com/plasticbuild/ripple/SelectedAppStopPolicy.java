package com.plasticbuild.ripple;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Immutable selection metadata only. No package, process, UI or permission operations. */
public final class SelectedAppStopPolicy {
    public static final int MAX_SELECTED = 3;
    public static final long REQUEST_MILLIS = 90_000;

    public static final class Target {
        public final String packageName, label;
        public final int uid;
        public final long versionCode, firstInstallTime, lastUpdateTime;
        public final boolean launchable, system, enabled, singlePackageUid;
        public Target(String packageName, String label, int uid, long versionCode,
                      long firstInstallTime, long lastUpdateTime, boolean launchable,
                      boolean system, boolean enabled, boolean singlePackageUid) {
            this.packageName = packageName; this.label = label; this.uid = uid;
            this.versionCode = versionCode; this.firstInstallTime = firstInstallTime;
            this.lastUpdateTime = lastUpdateTime; this.launchable = launchable;
            this.system = system; this.enabled = enabled; this.singlePackageUid = singlePackageUid;
        }
        public boolean sameInstallation(Target other) {
            return other != null && packageName.equals(other.packageName) && uid == other.uid &&
                versionCode == other.versionCode && firstInstallTime == other.firstInstallTime &&
                lastUpdateTime == other.lastUpdateTime;
        }
    }
    public static final class Protection {
        public final Set<String> packages;
        public final Set<Integer> uids;
        public Protection(Set<String> packages, Set<Integer> uids) {
            if (packages == null || uids == null) throw new IllegalArgumentException("protection_unavailable");
            this.packages = Collections.unmodifiableSet(new HashSet<>(packages));
            this.uids = Collections.unmodifiableSet(new HashSet<>(uids));
        }
    }
    public static final class Request {
        public final String token;
        public final long issuedElapsed, expiresElapsed;
        public final List<Target> targets;
        private Request(String token, long now, List<Target> targets) {
            this.token = token; this.issuedElapsed = now; this.expiresElapsed = now + REQUEST_MILLIS;
            this.targets = Collections.unmodifiableList(new ArrayList<>(targets));
        }
        public boolean current(long now) { return now >= issuedElapsed && now < expiresElapsed; }
    }
    public static boolean eligible(Target target, Protection protectedNow) {
        return target != null && protectedNow != null && packageName(target.packageName) &&
            target.label != null && !target.label.isEmpty() && target.label.length() <= 200 &&
            target.uid >= 10000 && target.versionCode >= 0 && target.firstInstallTime >= 0 &&
            target.lastUpdateTime >= target.firstInstallTime && target.launchable && !target.system &&
            target.enabled && target.singlePackageUid && !protectedNow.packages.contains(target.packageName) &&
            !protectedNow.uids.contains(target.uid) &&
            !target.packageName.equals("com.plasticbuild.ripple") &&
            !target.packageName.startsWith("com.plasticbuild.ripple.") &&
            !target.packageName.equals("com.android.settings");
    }
    public static boolean packageName(String value) {
        return value != null && value.length() <= 255 && value.matches("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+");
    }
    public static Request review(String token, long now, List<Target> targets, Protection protection) {
        if (token == null || !token.matches("[A-Za-z0-9-]{16,64}") || now < 0 ||
            now > Long.MAX_VALUE - REQUEST_MILLIS || targets == null || targets.isEmpty() ||
            targets.size() > MAX_SELECTED) throw new IllegalArgumentException("invalid_selection");
        Set<String> packages = new HashSet<>();
        for (Target target : targets) if (!eligible(target, protection) || !packages.add(target.packageName))
            throw new IllegalArgumentException("ineligible_selection");
        return new Request(token, now, targets);
    }
    private SelectedAppStopPolicy() {}
}
