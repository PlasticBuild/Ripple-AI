package com.plasticbuild.ripple;

import android.content.Context;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.inputmethod.EditorInfo;
import java.text.Normalizer;
import android.widget.*;
import java.util.*;

/** Collapsible pack inventory; the parent owns expansion and preference updates. */
public final class LanguagePackView extends LinearLayout {
 private final TextView summary,detail;
 private final ScrollView scroll;
 private final EditText filter;
 private final TextView empty;
 private final List<String> searchKeys=new ArrayList<>();
 private final LinearLayout rows;
 private final Handler main=new Handler(Looper.getMainLooper());
 private List<LanguagePacks.Pack> packs=Collections.emptyList();
 private boolean expanded,attached,loading,again;
 private Thread query;
 private int generation;

 public LanguagePackView(Context context){
  super(context);setOrientation(VERTICAL);setPadding(0,dp(8),0,0);
  detail=label("Downloads need Wi-Fi. English is built in. Deleted packs stay removed until you download them again.",12);
  summary=label("",14);summary.setPadding(0,dp(8),0,dp(8));
  filter=new EditText(context);
  filter.setHint("Find a language");filter.setSingleLine(true);filter.setMinHeight(dp(48));
  filter.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
  filter.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
  filter.addTextChangedListener(new TextWatcher(){
   public void beforeTextChanged(CharSequence s,int start,int count,int after){}
   public void onTextChanged(CharSequence s,int start,int before,int count){}
   public void afterTextChanged(Editable value){filterRows();scrollToFirstMatch();}
  });
  empty=label("No matching language packs. Try a different name or code.",14);
  empty.setVisibility(GONE);empty.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
  rows=new LinearLayout(context);rows.setOrientation(VERTICAL);
  scroll=new ScrollView(context);scroll.setFillViewport(false);scroll.setNestedScrollingEnabled(true);scroll.addView(rows,new ScrollView.LayoutParams(-1,-2));
  addView(detail,new LayoutParams(-1,-2));addView(summary,new LayoutParams(-1,-2));addView(filter,new LayoutParams(-1,-2));
  addView(empty,new LayoutParams(-1,-2));addView(scroll,new LayoutParams(-1,dp(360)));
  setVisibility(GONE);bindTheme();
 }
 private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
 private TextView label(String text,int size){TextView v=new TextView(getContext());v.setText(text);v.setTextSize(size);return v;}
 private Button button(String text,Runnable action){Button b=new Button(getContext());b.setText(text);b.setTextSize(12);b.setAllCaps(false);b.setMinWidth(0);b.setMinimumWidth(0);b.setPadding(dp(6),0,dp(6),0);b.setOnClickListener(v->action.run());b.setBackground(ThemeSupport.glassDrawable(getContext()));b.setTextColor(ThemeSupport.text(getContext()));return b;}

 public void expand(boolean value){expanded=value;setVisibility(value?VISIBLE:GONE);if(value)refresh();}
 public void refresh(){
  if(!expanded || !attached)return;
  if(!packs.isEmpty() && LanguagePacks.busy()){render();return;}
  if(loading){again=true;return;}
  loading=true;if(packs.isEmpty())summary.setText("Loading language packs…");
  final int request=++generation;
  final Context app=getContext().getApplicationContext();
  query=new Thread(()->{
   List<LanguagePacks.Pack> result=null;String failure=null;
   try{result=LanguagePacks.list(app);}catch(Exception e){failure=LanguagePacks.message(e);if(e instanceof InterruptedException)Thread.currentThread().interrupt();}
   final List<LanguagePacks.Pack> found=result;final String error=failure;
   main.post(()->{
    if(request!=generation)return;
    loading=false;query=null;if(!attached)return;
    if(found!=null){packs=found;render();}else summary.setText("Couldn’t read language packs. Close and reopen this menu to retry.\n"+error);
    if(again){again=false;refresh();}
   });
  },"circle-pack-inventory");query.setDaemon(true);query.start();
 }

 private void request(LanguagePacks.Pack pack,boolean delete){
  boolean started=delete?LanguagePacks.delete(getContext(),pack.tag):
   pack.installed?LanguagePacks.redownload(getContext(),pack.tag):LanguagePacks.install(getContext(),pack.tag);
  if(!started)summary.setText("Another pack is being prepared. Try again when it finishes.");
 }

 private static String normalized(String text){
  return Normalizer.normalize(text.trim().toLowerCase(Locale.ROOT),Normalizer.Form.NFD)
   .replaceAll("\\p{M}+","");
 }
 private void scrollToFirstMatch(){scroll.scrollTo(0,0);}
 private void filterRows(){
  String query=normalized(filter.getText().toString());
  boolean exactCode=false;
  if(query.length()>=2 && query.length()<=3){
   for(LanguagePacks.Pack pack:packs)if(query.equals(pack.tag)){exactCode=true;break;}
  }
  int shown=0;
  for(int i=0;i<rows.getChildCount();i++){
   boolean match=exactCode?query.equals(packs.get(i).tag):searchKeys.get(i).contains(query);
   rows.getChildAt(i).setVisibility(match?VISIBLE:GONE);
   if(match)shown++;
  }
  boolean noMatches=!packs.isEmpty() && shown==0;
  empty.setVisibility(noMatches?VISIBLE:GONE);
  scroll.setVisibility(noMatches?GONE:VISIBLE);
 }
 private void render(){
  bindTheme();rows.removeAllViews();searchKeys.clear();int installed=0;boolean busy=LanguagePacks.busy();
  boolean ready=OfflinePacks.ready(getContext());
  for(LanguagePacks.Pack pack:packs){
   if(pack.installed)installed++;
   Locale language=Locale.forLanguageTag(pack.tag);
   searchKeys.add(normalized(pack.name+" "+language.getDisplayLanguage(language)+" "+language.getDisplayLanguage()));
   LinearLayout row=new LinearLayout(getContext());row.setOrientation(HORIZONTAL);row.setGravity(android.view.Gravity.CENTER_VERTICAL);row.setPadding(0,dp(5),0,dp(5));
   LinearLayout labels=new LinearLayout(getContext());labels.setOrientation(VERTICAL);
   TextView name=label(pack.name,14),status=label("",12);name.setTextColor(ThemeSupport.text(getContext()));status.setTextColor(ThemeSupport.text(getContext()));
   String action=LanguagePacks.action(pack.tag),error=LanguagePacks.error(getContext(),pack.tag);
   status.setText(action!=null?action:!error.isEmpty()?error:pack.installed?"Installed":"Not downloaded");
   labels.addView(name,new LayoutParams(-1,-2));labels.addView(status,new LayoutParams(-1,-2));row.addView(labels,new LayoutParams(0,-2,1));
   if(pack.installed && ready){
    Button delete=button("Delete",()->request(pack,true));delete.setContentDescription("Delete "+pack.name+" language pack");delete.setEnabled(!busy);
    LayoutParams deleteSize=new LayoutParams(dp(64),dp(48));deleteSize.leftMargin=dp(4);row.addView(delete,deleteSize);
   }
   if(!pack.installed || ready){
    String verb=pack.installed?"Redownload":action==null && !error.isEmpty()?"Retry":"Download";
    Button download=button(verb,()->request(pack,false));download.setContentDescription(verb+" "+pack.name+" language pack");download.setEnabled(!busy);
    LayoutParams downloadSize=new LayoutParams(dp(100),dp(48));downloadSize.leftMargin=dp(4);row.addView(download,downloadSize);
   }
   rows.addView(row,new LayoutParams(-1,-2));
  }
  filterRows();
  if(!packs.isEmpty())summary.setText(installed+"/"+packs.size()+" language packs installed");
 }
 public void bindTheme(){int c=ThemeSupport.text(getContext());summary.setTextColor(c);detail.setTextColor(c);filter.setTextColor(c);filter.setHintTextColor(androidx.core.graphics.ColorUtils.setAlphaComponent(c,180));empty.setTextColor(c);setBackground(ThemeSupport.glassDrawable(getContext()));}
 protected void onAttachedToWindow(){super.onAttachedToWindow();attached=true;if(expanded)refresh();}
 protected void onDetachedFromWindow(){attached=false;generation++;if(query!=null)query.interrupt();query=null;loading=false;again=false;main.removeCallbacksAndMessages(null);super.onDetachedFromWindow();}
 protected void onConfigurationChanged(Configuration c){super.onConfigurationChanged(c);render();}
}
