package com.plasticbuild.ripple;
import android.content.*;
import android.content.res.ColorStateList;
import android.widget.*;

public final class EngineSupport {
    public static final String[] NAMES={"Local AI",AskBraveBrowser.NAME,"Lumo","Google","Duck.ai"};
 public static String displayName(String name){return AskBraveBrowser.LEGACY_NAME.equals(name)?AskBraveBrowser.NAME:name;}
 public static String label(String name){return CustomBrowserEngines.isId(name)?CustomBrowserEngines.label(name):CaptureProviderRoutes.isCustomId(name)?CaptureProviderRoutes.label(name):"Google".equals(name)?"Google AI":displayName(name);}
 private static String preferenceKey(String name){return "engine_enabled_"+(AskBraveBrowser.NAME.equals(displayName(name))?AskBraveBrowser.LEGACY_NAME:name);}
 private static SharedPreferences prefs(Context c){return c.getSharedPreferences("circle_custom",Context.MODE_PRIVATE);}
 public static boolean defaultEnabled(String name){name=displayName(name);return "Local AI".equals(name) || AskBraveBrowser.NAME.equals(name) || "Lumo".equals(name) || "Duck.ai".equals(name) || CaptureProviderRoutes.customEnabled(name);}
 private static boolean supported(String name){for(String n:NAMES)if(n.equals(name))return true;return CaptureProviderRoutes.customIds().contains(name)||CustomBrowserEngines.ids().contains(name);}
 public static java.util.List<String> orderedNames(Context c){
  CustomBrowserEngines.initialize(c);
  java.util.LinkedHashSet<String> order=new java.util.LinkedHashSet<>();
  String saved=c.getSharedPreferences("ui_prefs",Context.MODE_PRIVATE).getString("search_engine_order","");
  if(saved!=null)for(String raw:saved.split(",")){String name=displayName(raw.trim());if(supported(name))order.add(name);}
  java.util.Collections.addAll(order,NAMES);
  order.addAll(CaptureProviderRoutes.customIds());
  order.addAll(CustomBrowserEngines.ids());
  return new java.util.ArrayList<>(order);
 }
 public static boolean enabled(Context c,String name){
  name=displayName(name);
  CustomBrowserEngines.initialize(c);
  if(!supported(name))return false;
  if(CustomBrowserEngines.isId(name))return CustomBrowserEngines.enabled(name);
  if(CaptureProviderRoutes.isCustomId(name)&&!CaptureProviderRoutes.customEnabled(name))return false;
  SharedPreferences p=prefs(c);boolean any=false;for(String n:NAMES)if(p.getBoolean(preferenceKey(n),defaultEnabled(n)))any=true;
  for(String id:CaptureProviderRoutes.customIds())if(CaptureProviderRoutes.customEnabled(id)&&p.getBoolean(preferenceKey(id),true))any=true;
  for(String id:CustomBrowserEngines.ids())if(CustomBrowserEngines.enabled(id))any=true;
  return p.getBoolean(preferenceKey(name),defaultEnabled(name)) || (!any && "Local AI".equals(name));
 }
 public static synchronized boolean setEnabled(Context c,String name,boolean value){
  name=displayName(name);
  CustomBrowserEngines.initialize(c);
  if(!supported(name))return false;
  if(!value){boolean another=false;for(String n:orderedNames(c))if(!n.equals(name)&&enabled(c,n))another=true;if(!another)return false;}
  if(CustomBrowserEngines.isId(name))return CustomBrowserEngines.setEnabled(c,name,value);
  prefs(c).edit().putBoolean(preferenceKey(name),value).apply();return true;
 }
 /** A cold custom-provider default waits for metadata; raw disabled entries never gain the Local AI fallback here. */
 public static boolean preferredDefaultNeedsProviderRecords(Context c){
  CustomBrowserEngines.initialize(c);
  SharedPreferences enabled=prefs(c);
  String saved=c.getSharedPreferences("ui_prefs",Context.MODE_PRIVATE).getString("search_engine_order","");
  if(saved!=null)for(String raw:saved.split(",")){
   String name=displayName(raw.trim());boolean builtin=false;for(String n:NAMES)if(n.equals(name))builtin=true;
   if(builtin){if(enabled.getBoolean(preferenceKey(name),defaultEnabled(name)))return false;}
   else if(CaptureProviderRoutes.isCustomId(name)){if(enabled.getBoolean(preferenceKey(name),true))return true;}
   else if(CustomBrowserEngines.isId(name)&&CustomBrowserEngines.enabled(name))return false;
  }
  return false;
 }
 /** Changes only the saved order for future captures; never selects or sends in a live chat. */
 public static synchronized boolean startWith(Context c,String name){
  name=displayName(name);
  CustomBrowserEngines.initialize(c);
  if(!supported(name)||!enabled(c,name))return false;
  java.util.List<String> order=orderedNames(c);
  if(name.equals(order.get(0)))return true;
  order.remove(name);order.add(0,name);
  c.getSharedPreferences("ui_prefs",Context.MODE_PRIVATE).edit().putString("search_engine_order",String.join(",",order)).apply();
  return true;
 }
 public static Switch toggle(Context c,String name){Switch view=new Switch(c);view.setShowText(false);view.setMinimumHeight((int)(48*c.getResources().getDisplayMetrics().density));bind(view,name);return view;}
 public static void bind(Switch view,String name){
  Context c=view.getContext();view.setOnCheckedChangeListener(null);view.setChecked(enabled(c,name));view.setContentDescription("Enable "+label(name));
  int accent=ThemeSupport.accent(c);view.setThumbTintList(new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked},new int[]{}},new int[]{accent,ThemeSupport.isDark(c)?0xff929ca6:0xff77818a}));
  view.setTrackTintList(new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked},new int[]{}},new int[]{(accent&0xffffff)|0x88000000,0x507c8792}));
  view.setOnCheckedChangeListener((button,checked)->{if(!setEnabled(c,name,checked)){button.setChecked(true);Toast.makeText(c,"Keep at least one search engine enabled",Toast.LENGTH_SHORT).show();}});
 }
}
