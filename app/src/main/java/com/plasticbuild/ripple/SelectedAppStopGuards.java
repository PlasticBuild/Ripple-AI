package com.plasticbuild.ripple;

import java.util.Collections;
import java.util.List;

/**
 * Future bounded-polling hook, not an automation executor. No control profile has
 * been observed/approved, so production cannot authorize any accessibility click.
 */
final class SelectedAppStopGuards {
    private static final List<Profile> VERIFIED_PROFILES = Collections.emptyList();
    static boolean assistedAvailable() { return !VERIFIED_PROFILES.isEmpty(); }
    enum Step { FORCE_STOP, CONFIRM }
    static final class Profile {
        final String settingsPackage, settingsClass, forceId, forceText, confirmId, confirmText;
        final int settingsUid;
        Profile(String pkg, int uid, String activityClass, String forceId, String forceText,
                String confirmId, String confirmText) {
            this.settingsPackage=pkg; this.settingsUid=uid; this.settingsClass=activityClass;
            this.forceId=forceId; this.forceText=forceText; this.confirmId=confirmId; this.confirmText=confirmText;
        }
    }
    static final class Proof {
        final String settingsPackage, settingsClass, targetPackageWitness, nodeId, nodeText, nodeClass;
        final int settingsUid, windowId, matches;
        final boolean active, focused, visible, enabled, clickable, foreignOverlay;
        Proof(String pkg, int uid, String activityClass, String target, int windowId,
              String nodeId, String text, String nodeClass, int matches, boolean active,
              boolean focused, boolean visible, boolean enabled, boolean clickable, boolean foreignOverlay) {
            this.settingsPackage=pkg; this.settingsUid=uid; this.settingsClass=activityClass;
            this.targetPackageWitness=target; this.windowId=windowId; this.nodeId=nodeId;
            this.nodeText=text; this.nodeClass=nodeClass; this.matches=matches; this.active=active;
            this.focused=focused; this.visible=visible; this.enabled=enabled; this.clickable=clickable;
            this.foreignOverlay=foreignOverlay;
        }
    }
    /** Not persisted or restored. A click is consumed BEFORE attempting it; failure cannot retry. */
    static final class Budget {
        private boolean forceAttempted, confirmAttempted, cancelled;
        void cancel() { cancelled=true; }
        boolean claim(Profile compiledProfile, Proof proof, SelectedAppStopPolicy.Request request,
                      SelectedAppStopPolicy.Target current, SelectedAppStopPolicy.Protection protection,
                      Step step, long now, boolean enabledNow, boolean serviceConnected) {
            if (cancelled || request==null || current==null || !enabledNow || !serviceConnected || !request.current(now) ||
                request.targets.size()!=1 || !request.targets.get(0).sameInstallation(current) ||
                !SelectedAppStopPolicy.eligible(current, protection) ||
                !matches(compiledProfile, proof, current.packageName, step)) return false;
            if (step==Step.FORCE_STOP) {
                if (forceAttempted || confirmAttempted) return false;
                forceAttempted=true; return true;
            }
            if (!forceAttempted || confirmAttempted) return false;
            confirmAttempted=true; return true;
        }
    }
    // Package-private pure matcher is testable. Android must choose only VERIFIED_PROFILES,
    // capture proof from the current Settings root, then recapture the SAME root/node immediately
    // before ACTION_CLICK on Main. Label equality without package witness is insufficient.
    static boolean matches(Profile p, Proof proof, String target, Step step) {
        return p!=null && proof!=null && p.settingsPackage.equals(proof.settingsPackage) &&
            p.settingsUid==proof.settingsUid && p.settingsClass.equals(proof.settingsClass) &&
            target.equals(proof.targetPackageWitness) && proof.windowId>=0 && proof.matches==1 &&
            proof.active && proof.focused && proof.visible && proof.enabled && proof.clickable &&
            !proof.foreignOverlay && "android.widget.Button".equals(proof.nodeClass) &&
            (step==Step.FORCE_STOP?p.forceId:p.confirmId).equals(proof.nodeId) &&
            (step==Step.FORCE_STOP?p.forceText:p.confirmText).equals(proof.nodeText);
    }
    private SelectedAppStopGuards() {}
}
