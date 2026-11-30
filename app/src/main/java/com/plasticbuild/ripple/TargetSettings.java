package com.plasticbuild.ripple;
import android.content.Context;
import android.content.res.Configuration;
import android.view.View;
import android.widget.*;
import java.util.function.Consumer;

/** Native controls embedded in each existing expanded overlay card. */
public final class TargetSettings extends LinearLayout {
    int screen,orientation,referenceWidth,referenceHeight,barWidth,portraitWidth;Consumer<int[]> update;
    private boolean bound;
    private boolean boundFoldable;
    private int boundScreen,boundOrientation,boundBarWidth,boundPortraitWidth,boundNightMode,boundAccent,boundGlass;
    private float boundDensity,boundFontScale;
    public TargetSettings(Context c){super(c);setOrientation(VERTICAL);AppearanceObserver.observe(this,this::refreshAppearance);}
    private void refreshAppearance(){
        Context context=getContext();int text=ThemeSupport.text(context);
        android.content.res.ColorStateList accent=android.content.res.ColorStateList.valueOf(ThemeSupport.accent(context));
        for(int i=0;i<getChildCount();i++){
            View child=getChildAt(i);
            if(child instanceof TextView)((TextView)child).setTextColor(text);
            if(child instanceof Button)child.setBackground(ThemeSupport.glassDrawable(context));
            if(child instanceof SeekBar){((SeekBar)child).setProgressTintList(accent);((SeekBar)child).setThumbTintList(accent);}
        }
        boundNightMode=ThemeSupport.isDark(context)?Configuration.UI_MODE_NIGHT_YES:Configuration.UI_MODE_NIGHT_NO;
        boundAccent=ThemeSupport.accent(context);boundGlass=ThemeSupport.glassTop(context);
    }
    int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    public void bind(int screen,int orientation,int referenceWidth,int referenceHeight,int barWidth,int portraitWidth,Consumer<int[]> update){
        // Compose can update the callback or geometry without changing these controls.
        // Refresh both before returning so a pending slider edit uses the latest segment.
        this.update=update;this.referenceWidth=referenceWidth;this.referenceHeight=referenceHeight;
        int landscape=OverlayBar.normalize(barWidth),portrait=OverlayBar.normalize(portraitWidth>0?portraitWidth:barWidth);
        Configuration configuration=getResources().getConfiguration();
        int nightMode=ThemeSupport.isDark(getContext())?Configuration.UI_MODE_NIGHT_YES:Configuration.UI_MODE_NIGHT_NO,accent=ThemeSupport.accent(getContext()),glass=ThemeSupport.glassTop(getContext());
        float density=getResources().getDisplayMetrics().density,fontScale=configuration.fontScale;
        boolean foldable=FoldableDevice.supportsDisplayTargeting(getContext());
        // Compare against the last input, not mutable values from an in-progress drag.
        if(bound&&screen==boundScreen&&orientation==boundOrientation&&landscape==boundBarWidth&&portrait==boundPortraitWidth
            &&foldable==boundFoldable&&nightMode==boundNightMode&&accent==boundAccent&&glass==boundGlass&&Float.compare(density,boundDensity)==0&&Float.compare(fontScale,boundFontScale)==0)return;
        bound=true;boundScreen=screen;boundOrientation=orientation;boundBarWidth=landscape;boundPortraitWidth=portrait;
        boundNightMode=nightMode;boundAccent=accent;boundGlass=glass;boundDensity=density;boundFontScale=fontScale;
        boundFoldable=foldable;
        this.screen=screen;this.orientation=orientation;this.barWidth=landscape;this.portraitWidth=portrait;removeAllViews();
        if(foldable)addChoice("Screen",new String[]{"Both screens","Outer screen","Inner screen"},screen,true);
        addChoice("Orientation",new String[]{"Both orientations","Portrait","Landscape"},orientation,false);
        addWidth(true);
        addWidth(false);
        TextView hint=label("Centered in both orientations; shrinks to fit the screen. Choose a smaller value than the available width to see a change.");hint.setTextSize(12);addView(hint);
    }
    TextView label(String value){TextView t=new TextView(getContext());t.setText(value);t.setTextSize(14);t.setTextColor(ThemeSupport.text(getContext()));t.setPadding(0,dp(8),0,dp(4));return t;}
    void publish(){update.accept(new int[]{screen,orientation,referenceWidth,referenceHeight,barWidth,portraitWidth});}
    int width(boolean portrait){return portrait?portraitWidth:barWidth;}
    void addWidth(boolean portrait){
        String name=portrait?"Portrait":"Landscape";
        TextView title=label(name+" bar max width: "+width(portrait)+" dp");addView(title);
        SeekBar slider=new SeekBar(getContext());slider.setMax((OverlayBar.MAX_WIDTH-OverlayBar.MIN_WIDTH)/10);slider.setProgress((width(portrait)-OverlayBar.MIN_WIDTH)/10);
        android.content.res.ColorStateList tint=android.content.res.ColorStateList.valueOf(ThemeSupport.accent(getContext()));slider.setProgressTintList(tint);slider.setThumbTintList(tint);
        slider.setContentDescription(name+" bottom bar maximum width in dp");
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            int start;boolean tracking;
            public void onStartTrackingTouch(SeekBar b){start=width(portrait);tracking=true;}
            public void onProgressChanged(SeekBar b,int progress,boolean user){if(!user)return;int value=OverlayBar.MIN_WIDTH+progress*10;if(portrait)portraitWidth=value;else barWidth=value;title.setText(name+" bar max width: "+value+" dp");if(!tracking)publish();}
            public void onStopTrackingTouch(SeekBar b){tracking=false;if(width(portrait)!=start)publish();}
        });addView(slider,new LayoutParams(-1,dp(48)));
    }
    void addChoice(String label,String[] options,int selected,boolean isScreen){
        addView(label(label));
        Button button=new Button(getContext());button.setAllCaps(false);button.setText(options[Math.max(0,Math.min(2,selected))]);button.setTextColor(ThemeSupport.text(getContext()));button.setBackground(ThemeSupport.glassDrawable(getContext()));
        button.setOnClickListener(v->{
            PopupWindow popup=new PopupWindow(getContext());LinearLayout menu=new LinearLayout(getContext());menu.setOrientation(VERTICAL);menu.setPadding(dp(8),dp(8),dp(8),dp(8));menu.setBackground(ThemeSupport.glassDrawable(getContext()));
            for(int i=0;i<options.length;i++){final int choice=i;Button item=new Button(getContext());item.setText(options[i]);item.setAllCaps(false);item.setTextColor(ThemeSupport.text(getContext()));item.setBackgroundColor(android.graphics.Color.TRANSPARENT);item.setOnClickListener(w->{popup.dismiss();if(choice==(isScreen?screen:orientation))return;if(isScreen)screen=choice;else orientation=choice;int[] size=OverlayRules.targetSize(getContext(),boundFoldable?screen:0,orientation);referenceWidth=size[0];referenceHeight=size[1];publish();});menu.addView(item,new LayoutParams(-1,dp(48)));}
            popup.setContentView(menu);popup.setWidth(Math.max(button.getWidth(),dp(220)));popup.setHeight(-2);popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));popup.setOutsideTouchable(true);popup.setFocusable(true);popup.setElevation(dp(8));popup.showAsDropDown(button);
        });addView(button,new LayoutParams(-1,dp(48)));
    }
}
