package com.plasticbuild.ripple;

import android.content.Context;
import android.app.Dialog;
import android.view.*;
import android.widget.*;
import java.util.function.Consumer;

/** Title expands the card; the separate pencil opens the glass rename dialog. */
// Platform widget colors/drawables are supplied explicitly by ThemeSupport.
@android.annotation.SuppressLint("AppCompatCustomView")
public final class OverlayNameView extends TextView {
    private String custom;private int screen,orientation;private Consumer<String> update;private Runnable expand;
    private final boolean pencil;
    private final android.graphics.Paint icon=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
    public OverlayNameView(Context c,boolean pencil){super(c);this.pencil=pencil;setTextSize(15);setMaxLines(2);setEllipsize(android.text.TextUtils.TruncateAt.END);setPadding(dp(4),dp(8),dp(4),dp(8));setOnClickListener(v->{if(pencil)rename();else if(expand!=null)expand.run();});}
    int dp(int value){return Math.round(value*getResources().getDisplayMetrics().density);}
    public void bind(String custom,int screen,int orientation,Consumer<String> update,Runnable expand){this.custom=custom;this.screen=screen;this.orientation=orientation;this.update=update;this.expand=expand;String title=OverlayNames.title(custom,screen,orientation);setText(pencil?"":title);setTextColor(ThemeSupport.text(getContext()));setContentDescription(pencil?"Rename overlay "+title:title+", expand or collapse settings");invalidate();}
    @Override protected void onMeasure(int width,int height){if(pencil)setMeasuredDimension(resolveSize(dp(48),width),resolveSize(dp(48),height));else super.onMeasure(width,height);}
    @Override protected void onDraw(android.graphics.Canvas canvas){
        if(!pencil){super.onDraw(canvas);return;}
        canvas.save();canvas.translate(getWidth()/2f,getHeight()/2f);canvas.rotate(45);
        icon.setColor(ThemeSupport.text(getContext()));icon.setStyle(android.graphics.Paint.Style.STROKE);icon.setStrokeWidth(dp(2));icon.setStrokeJoin(android.graphics.Paint.Join.ROUND);
        canvas.drawRect(-dp(3),-dp(10),dp(3),dp(5),icon);canvas.drawLine(-dp(3),-dp(6),dp(3),-dp(6),icon);
        canvas.drawLine(-dp(3),dp(5),0,dp(10),icon);canvas.drawLine(0,dp(10),dp(3),dp(5),icon);canvas.restore();
    }
    void rename(){
        Dialog dialog=new Dialog(getContext());dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout panel=new LinearLayout(getContext());panel.setOrientation(LinearLayout.VERTICAL);panel.setPadding(dp(20),dp(20),dp(20),dp(20));panel.setBackground(ThemeSupport.glassDrawable(getContext()));
        TextView title=new TextView(getContext());title.setText("Overlay name");title.setTextSize(18);title.setTextColor(ThemeSupport.text(getContext()));panel.addView(title);
        EditText edit=new EditText(getContext());edit.setSingleLine(true);edit.setText(custom==null?"":custom);edit.setHint(OverlayNames.title(null,screen,orientation));edit.setTextColor(ThemeSupport.text(getContext()));edit.setHintTextColor(ThemeSupport.text(getContext()));edit.setSelectAllOnFocus(true);panel.addView(edit,new LinearLayout.LayoutParams(-1,-2));
        TextView hint=new TextView(getContext());hint.setText("Leave blank to follow screen and orientation.");hint.setTextSize(12);hint.setTextColor(ThemeSupport.text(getContext()));panel.addView(hint);
        LinearLayout actions=new LinearLayout(getContext());
        for(String label:new String[]{"Cancel","Save"}){Button b=new Button(getContext());b.setAllCaps(false);b.setText(label);b.setTextColor(ThemeSupport.text(getContext()));b.setBackgroundColor(android.graphics.Color.TRANSPARENT);b.setOnClickListener(v->{if("Save".equals(label)&&update!=null)update.accept(OverlayNames.normalized(edit.getText().toString()));dialog.dismiss();});actions.addView(b,new LinearLayout.LayoutParams(0,dp(48),1));}panel.addView(actions);
        NativeAppFontBinding.bind(panel);
        dialog.setContentView(panel);Window window=dialog.getWindow();if(window!=null){window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));WindowBackdropBlur.install(window);window.setLayout(Math.min(getResources().getDisplayMetrics().widthPixels-dp(32),dp(440)),-2);window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);}
        dialog.show();if(window!=null)window.setLayout(Math.min(getResources().getDisplayMetrics().widthPixels-dp(32),dp(440)),-2);
    }
}
