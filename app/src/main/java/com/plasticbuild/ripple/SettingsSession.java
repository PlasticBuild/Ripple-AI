package com.plasticbuild.ripple;

import android.content.*;
import android.provider.Settings;

/** Preview visibility belongs to the resumed settings activity, never saved user choice. */
public final class SettingsSession {
    private static volatile boolean preview;
    public static boolean preview(){return preview;}
    public static boolean setPreview(Context c,boolean value){
        boolean changed=preview!=value;preview=value;
        SharedPreferences p=c.getSharedPreferences("app_prefs",0);
        if(p.getBoolean("bubble_enabled",false))p.edit().putBoolean("bubble_enabled",false).apply();
        return changed;
    }
    public static boolean accessibilityEnabled(Context c){
        if(Settings.Secure.getInt(c.getContentResolver(),"accessibility_enabled",0)!=1)return false;
        String enabled=Settings.Secure.getString(c.getContentResolver(),"enabled_accessibility_services");
        ComponentName ours=new ComponentName(c,com.plasticbuild.ripple.RippleAccessibilityService.class);
        if(enabled!=null)for(String item:enabled.split(":"))if(ours.equals(ComponentName.unflattenFromString(item)))return true;
        return false;
    }
    public static boolean assistantEnabled(Context c){
        android.app.role.RoleManager roles=c.getSystemService(android.app.role.RoleManager.class);
        if(roles!=null&&roles.isRoleAvailable(android.app.role.RoleManager.ROLE_ASSISTANT)&&roles.isRoleHeld(android.app.role.RoleManager.ROLE_ASSISTANT))return true;
        ComponentName ours=new ComponentName(c,com.plasticbuild.ripple.RippleVoiceService.class);
        String current=Settings.Secure.getString(c.getContentResolver(),"voice_interaction_service");
        return ours.equals(current==null?null:ComponentName.unflattenFromString(current));
    }
    public static boolean showAccess(boolean enabled,boolean advanced){return advanced==enabled;}
}
