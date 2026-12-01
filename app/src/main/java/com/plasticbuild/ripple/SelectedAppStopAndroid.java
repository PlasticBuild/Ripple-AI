package com.plasticbuild.ripple;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.provider.Telephony;
import android.telecom.TelecomManager;
import android.view.accessibility.AccessibilityManager;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Explicit manual AppInfo handoff only until device-specific control profiles are verified. */
public final class SelectedAppStopAndroid {
    public enum Status { RUNNING, STOPPED_VERIFIED, ALREADY_STOPPED, MANUAL_REQUIRED,
        REFUSED, CANCELLED, FAILED, UNKNOWN }
    public static final class Candidate {
        public final String packageName,label;
        public final int uid;
        public final long versionCode,firstInstallTime,lastUpdateTime;
        private final SelectedAppStopPolicy.Target identity;
        private Candidate(SelectedAppStopPolicy.Target t) {
            identity=t; packageName=t.packageName; label=t.label; uid=t.uid; versionCode=t.versionCode;
            firstInstallTime=t.firstInstallTime; lastUpdateTime=t.lastUpdateTime;
        }
    }
    public static final class ReviewedRequest {
        public final String token;
        public final List<Candidate> targets;
        private final SelectedAppStopPolicy.Request identity;
        private ReviewedRequest(SelectedAppStopPolicy.Request r) {
            identity=r; token=r.token; List<Candidate> copy=new ArrayList<>();
            for(SelectedAppStopPolicy.Target t:r.targets)copy.add(new Candidate(t));
            targets=Collections.unmodifiableList(copy);
        }
    }
    public static final class Outcome {
        public final String packageName;
        public final Status status;
        private Outcome(String target,Status status){packageName=target;this.status=status;}
    }
    public static final class Result {
        public final String token,targetPackage,messageCode;
        public final Status status;
        public final List<Outcome> outcomes;
        private Result(String token,String target,Status status,String message) {
            this.token=token;targetPackage=target;this.status=status;messageCode=message;
            outcomes=target==null?Collections.emptyList():Collections.singletonList(new Outcome(target,status));
        }
    }
    // At most one in-memory reviewed handoff. No preferences, worker, alarm, restore or boot path.
    private static ReviewedRequest active;
    private static Result last=new Result(null,null,Status.UNKNOWN,"no_active_request");

    /** Only call from explicit Choose apps. Reads launchable package metadata; never process/PSS data. */
    public static List<Candidate> candidates(Context context) throws Exception {
        SelectedAppStopPolicy.Protection protection=protectedNow(context);
        PackageManager pm=context.getPackageManager();
        LinkedHashMap<String,Candidate> result=new LinkedHashMap<>();
        Intent launcher=new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        for(ResolveInfo resolved:pm.queryIntentActivities(launcher,0)) {
            if(resolved.activityInfo==null)continue;
            String pkg=resolved.activityInfo.packageName;
            try {
                SelectedAppStopPolicy.Target t=target(context,pkg);
                if(SelectedAppStopPolicy.eligible(t,protection))result.put(pkg,new Candidate(t));
            } catch(PackageManager.NameNotFoundException ignored) { /* Removed during this metadata read. */ }
            if(result.size()>500)throw new IllegalStateException("candidate_limit");
        }
        List<Candidate> sorted=new ArrayList<>(result.values());
        sorted.sort(Comparator.comparing((Candidate c)->c.label).thenComparing(c->c.packageName));
        return Collections.unmodifiableList(sorted);
    }
    /** No side effects. Snapshot only after the user explicitly reviews their selection. */
    public static ReviewedRequest review(Context context,List<String> selectedPackages) throws Exception {
        if(selectedPackages==null||selectedPackages.isEmpty()||selectedPackages.size()>3)
            throw new IllegalArgumentException("invalid_selection");
        List<SelectedAppStopPolicy.Target> selected=new ArrayList<>();
        for(String pkg:new ArrayList<>(selectedPackages))selected.add(target(context,pkg));
        return new ReviewedRequest(SelectedAppStopPolicy.review(UUID.randomUUID().toString(),
            SystemClock.elapsedRealtime(),selected,protectedNow(context)));
    }
    /** Quick return; intentional Settings pause does not cancel or launch further operations. */
    public static synchronized Result begin(Context context,ReviewedRequest request,BooleanSupplier enabledNow) {
        main();
        if(request==null)return refused(null,"missing_reviewed_request");
        if(active!=null && !active.identity.current(SystemClock.elapsedRealtime()))active=null;
        if(active!=null && last.status==Status.MANUAL_REQUIRED)return refused(request,"another_manual_handoff_pending");
        try {
            if(!enabledNow.getAsBoolean())return refused(request,"feature_disabled");
            if(!request.identity.current(SystemClock.elapsedRealtime()))return refused(request,"review_expired");
            // Empty OEM proof registry: hand off ONE app; never silently run a selected batch.
            if(request.targets.size()!=1)return refused(request,"choose_one_app_info_target");
            SelectedAppStopPolicy.Target current=target(context,request.targets.get(0).packageName);
            if(!request.identity.targets.get(0).sameInstallation(current)||
                !SelectedAppStopPolicy.eligible(current,protectedNow(context)))return refused(request,"target_changed_or_protected");
            if(stopped(context,current.packageName)) {
                active=null;return last=result(request,Status.ALREADY_STOPPED,"stopped_flag_already_set");
            }
            Intent intent=appInfoIntent(context,current.packageName);
            // Last disable/expiry check immediately before the only handoff side effect.
            if(!enabledNow.getAsBoolean()||!request.identity.current(SystemClock.elapsedRealtime()))
                return refused(request,"feature_disabled_or_review_expired");
            active=request;
            context.startActivity(intent);
            return last=result(request,Status.MANUAL_REQUIRED,"app_info_manual_force_stop");
        } catch(Exception failure) {
            if(active==request)active=null;
            return last=result(request,Status.FAILED,"app_info_unavailable_or_identity_unconfirmed");
        }
    }
    /** Pure status snapshot. No polling, navigation, node reads or process actions. */
    public static synchronized Result status(String token) {
        return token!=null&&token.equals(last.token)?last:new Result(token,null,Status.UNKNOWN,"unknown_session");
    }
    /** Exact token only. Does not press Back or interact with the system screen. */
    public static synchronized Result cancel(String token) {
        if(active==null||token==null||!token.equals(active.token))return status(token);
        last=result(active,Status.CANCELLED,"user_cancelled");active=null;return last;
    }
    /** Explicit Check stopped state after returning; a tap/dialog result is never proof of stopping. */
    public static synchronized Result verifyStopped(Context context,String token,BooleanSupplier enabledNow) {
        main();
        if(active==null||token==null||!token.equals(active.token)||last.status!=Status.MANUAL_REQUIRED)return status(token);
        ReviewedRequest request=active;
        try {
            if(!enabledNow.getAsBoolean()||!request.identity.current(SystemClock.elapsedRealtime())) {
                active=null;return last=result(request,Status.CANCELLED,"disabled_or_expired");
            }
            SelectedAppStopPolicy.Target current=target(context,request.targets.get(0).packageName);
            if(!request.identity.targets.get(0).sameInstallation(current)||
                !SelectedAppStopPolicy.eligible(current,protectedNow(context))) {
                active=null;return last=result(request,Status.REFUSED,"target_changed_or_protected");
            }
            if(stopped(context,current.packageName)) {
                active=null;return last=result(request,Status.STOPPED_VERIFIED,"stopped_flag_verified");
            }
            return last=result(request,Status.MANUAL_REQUIRED,"stopped_flag_not_set");
        } catch(Exception ignored) {
            active=null;return last=result(request,Status.FAILED,"stopped_state_unconfirmed");
        }
    }
    public static boolean assistedAvailable(){return SelectedAppStopGuards.assistedAvailable();}

    /** Explicit shortcut only. No Optimize/Clean button is pressed; no RAM benefit is asserted. */
    public static boolean openSamsungDeviceCare(Context context,BooleanSupplier enabledNow) {
        main();
        try {
            if(!enabledNow.getAsBoolean())return false;
            PackageManager pm=context.getPackageManager();
            if("samsung".equalsIgnoreCase(Build.MANUFACTURER)) {
                for(String pkg:new String[]{"com.samsung.android.lool","com.samsung.android.sm"}) {
                    try {
                        ApplicationInfo ai=pm.getApplicationInfo(pkg,0);
                        Intent launch=pm.getLaunchIntentForPackage(pkg);
                        if(system(ai)&&ai.enabled&&launch!=null&&safeSystemResolve(pm,launch,pkg)) {
                            if(!enabledNow.getAsBoolean())return false;
                            context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));return true;
                        }
                    } catch(PackageManager.NameNotFoundException ignored) { }
                }
            }
            Intent settings=new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if(!safeSystemResolve(pm,settings,"com.android.settings")||!enabledNow.getAsBoolean())return false;
            context.startActivity(settings);return true;
        } catch(Exception ignored){return false;}
    }
    private static Result result(ReviewedRequest r,Status status,String message) {
        return new Result(r.token,r.targets.size()==1?r.targets.get(0).packageName:null,status,message);
    }
    private static Result refused(ReviewedRequest request,String message) {
        return request==null?new Result(null,null,Status.REFUSED,message):result(request,Status.REFUSED,message);
    }
    private static void main(){if(Looper.myLooper()!=Looper.getMainLooper())throw new IllegalStateException("main_thread_required");}
    private static boolean system(ApplicationInfo ai){return (ai.flags&(ApplicationInfo.FLAG_SYSTEM|ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))!=0;}
    private static boolean stopped(Context context,String pkg)throws Exception {
        return (context.getPackageManager().getApplicationInfo(pkg,0).flags&ApplicationInfo.FLAG_STOPPED)!=0;
    }
    private static SelectedAppStopPolicy.Target target(Context context,String pkg)throws Exception {
        if(!SelectedAppStopPolicy.packageName(pkg))throw new IllegalArgumentException("invalid_package");
        PackageManager pm=context.getPackageManager();PackageInfo info=pm.getPackageInfo(pkg,0);
        ApplicationInfo ai=info.applicationInfo;
        if(ai==null)throw new IllegalArgumentException("application_info_unavailable");
        String[] uidPackages=pm.getPackagesForUid(ai.uid);
        boolean sole=uidPackages!=null&&uidPackages.length==1&&pkg.equals(uidPackages[0]);
        return new SelectedAppStopPolicy.Target(pkg,pm.getApplicationLabel(ai).toString(),ai.uid,
            info.getLongVersionCode(),info.firstInstallTime,info.lastUpdateTime,
            pm.getLaunchIntentForPackage(pkg)!=null&&!pm.isInstantApp(pkg),system(ai),
            ai.enabled&&(ai.flags&ApplicationInfo.FLAG_SUSPENDED)==0,sole);
    }
    private static Intent appInfoIntent(Context context,String pkg) {
        Intent intent=new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.fromParts("package",pkg,null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if(!safeSystemResolve(context.getPackageManager(),intent,"com.android.settings"))
            throw new IllegalStateException("trusted_settings_unavailable");
        return intent;
    }
    private static boolean safeSystemResolve(PackageManager pm,Intent intent,String expectedPackage) {
        ResolveInfo r=pm.resolveActivity(intent,PackageManager.MATCH_DEFAULT_ONLY);
        if(r==null||r.activityInfo==null||!r.activityInfo.enabled||!r.activityInfo.exported||
            !expectedPackage.equals(r.activityInfo.packageName)||!system(r.activityInfo.applicationInfo))return false;
        intent.setComponent(new ComponentName(r.activityInfo.packageName,r.activityInfo.name));return true;
    }
    private static void protectResolved(PackageManager pm,Set<String> packages,Intent intent) {
        for(ResolveInfo r:pm.queryIntentActivities(intent,0))if(r.activityInfo!=null)packages.add(r.activityInfo.packageName);
        ResolveInfo r=pm.resolveActivity(intent,PackageManager.MATCH_DEFAULT_ONLY);
        if(r!=null&&r.activityInfo!=null)packages.add(r.activityInfo.packageName);
    }
    private static SelectedAppStopPolicy.Protection protectedNow(Context context)throws Exception {
        PackageManager pm=context.getPackageManager();Set<String> packages=new HashSet<>();Set<Integer> uids=new HashSet<>();
        packages.add(context.getPackageName());packages.add("com.android.settings");packages.add("android");
        uids.add(context.getApplicationInfo().uid);
        Intent home=new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo defaultHome=pm.resolveActivity(home,PackageManager.MATCH_DEFAULT_ONLY);
        if(defaultHome==null||defaultHome.activityInfo==null)throw new IllegalStateException("launcher_identity_unavailable");
        protectResolved(pm,packages,home);
        protectResolved(pm,packages,new Intent(Intent.ACTION_DIAL));
        protectResolved(pm,packages,new Intent(Intent.ACTION_SENDTO,Uri.parse("smsto:")));
        protectResolved(pm,packages,new Intent(Intent.ACTION_ASSIST));
        String sms=Telephony.Sms.getDefaultSmsPackage(context);if(sms!=null)packages.add(sms);
        TelecomManager telecom=context.getSystemService(TelecomManager.class);
        if(telecom!=null&&telecom.getDefaultDialerPackage()!=null)packages.add(telecom.getDefaultDialerPackage());
        InputMethodManager ime=context.getSystemService(InputMethodManager.class);
        AccessibilityManager access=context.getSystemService(AccessibilityManager.class);
        DevicePolicyManager policy=context.getSystemService(DevicePolicyManager.class);
        if(ime==null||access==null||policy==null)throw new IllegalStateException("protected_roles_unavailable");
        for(InputMethodInfo input:ime.getEnabledInputMethodList())packages.add(input.getPackageName());
        for(AccessibilityServiceInfo service:access.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK))
            if(service.getResolveInfo()!=null&&service.getResolveInfo().serviceInfo!=null)packages.add(service.getResolveInfo().serviceInfo.packageName);
        List<ComponentName> admins=policy.getActiveAdmins();if(admins!=null)for(ComponentName admin:admins)packages.add(admin.getPackageName());
        for(String key:new String[]{"assistant","voice_interaction_service","default_input_method"}) {
            String value=Settings.Secure.getString(context.getContentResolver(),key);
            ComponentName component=value==null?null:ComponentName.unflattenFromString(value);
            if(component!=null)packages.add(component.getPackageName());
        }
        for(String pkg:packages)try{uids.add(pm.getApplicationInfo(pkg,0).uid);}catch(PackageManager.NameNotFoundException ignored){}
        return new SelectedAppStopPolicy.Protection(packages,uids);
    }
    private SelectedAppStopAndroid(){}
}
