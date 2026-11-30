package com.plasticbuild.ripple;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.widget.Button;
/** Shared control bounds and geometric glyphs; material follows the interface theme. */
// Platform widget colors/drawables are supplied explicitly by ThemeSupport.
@android.annotation.SuppressLint("AppCompatCustomView")
public final class CloseButton extends Button {
 private final boolean overflow;
 private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
 private Shader glassShader;
 private int shaderWidth,shaderHeight,shaderTop,shaderBottom;
 private GradientDrawable material;
 private ThemeStyle materialStyle;
 private SharedPreferences preferences;
 private final Runnable refreshTheme=()->{material=null;glassShader=null;invalidate();};
 private final SharedPreferences.OnSharedPreferenceChangeListener themeChanged=(prefs,key)->{
  if(AppearancePreferences.isAppearanceKey(key)){removeCallbacks(refreshTheme);post(refreshTheme);}
 };
 /** Reuse the shader until geometry or the system palette changes. */
 private Shader glassShader(){
  int width=getWidth(),height=getHeight();
  int top=ThemeSupport.glassTop(getContext()),bottom=ThemeSupport.glassBottom(getContext());
  if(glassShader==null || width!=shaderWidth || height!=shaderHeight || top!=shaderTop || bottom!=shaderBottom){
   glassShader=new LinearGradient(0,0,width,height,top,bottom,Shader.TileMode.CLAMP);
   shaderWidth=width;shaderHeight=height;shaderTop=top;shaderBottom=bottom;
  }
  return glassShader;
 }
 public CloseButton(Context context,Runnable close){this(context,close,false);}
 public CloseButton(Context context,Runnable close,boolean overflow){super(context);this.overflow=overflow;setText("");setContentDescription(overflow?"More options":"Close");setAllCaps(false);setMinWidth(0);setMinimumWidth(0);setMinHeight(0);setMinimumHeight(0);setPadding(0,0,0,0);setBackground(null);bind(this,close);}
 public static void bind(Button button,Runnable close){button.setOnClickListener(v->close.run());}
 public void setBackground(Drawable ignored){super.setBackground(null);}
 @Override protected void onAttachedToWindow(){
  super.onAttachedToWindow();
  preferences=getContext().getSharedPreferences("circle_custom",0);
  preferences.registerOnSharedPreferenceChangeListener(themeChanged);refreshTheme.run();
 }
 @Override protected void onDetachedFromWindow(){
  if(preferences!=null){preferences.unregisterOnSharedPreferenceChangeListener(themeChanged);preferences=null;}
  removeCallbacks(refreshTheme);super.onDetachedFromWindow();
 }
 protected void onConfigurationChanged(Configuration config){super.onConfigurationChanged(config);refreshTheme.run();}
 private void drawMaterial(Canvas canvas,ThemeStyle style,float size,float x,float y){
  Context context=getContext();
  if(material==null||materialStyle!=style){
   material=ThemeSupport.glassDrawable(context);materialStyle=style;
  }
  material.setBounds(Math.round(x-size/2),Math.round(y-size/2),Math.round(x+size/2),Math.round(y+size/2));
  material.setCornerRadius(ThemeSupport.cornerRadius(context,size/2));
  material.draw(canvas);
 }
 protected void onDraw(Canvas c){
  float size=Math.min(getWidth(),getHeight()),x=getWidth()/2f,y=getHeight()/2f;
  ThemeStyle style=InterfaceTheme.current(getContext());
  if(style==ThemeStyle.CLASSIC){
   paint.setStyle(Paint.Style.FILL);paint.setShader(glassShader());
   c.drawCircle(x,y,size/2,paint);paint.setShader(null);
   paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(size/48f);
   paint.setColor(ThemeSupport.glassOutline(getContext()));
   c.drawCircle(x,y,size/2-size/96f,paint);
  }else drawMaterial(c,style,size,x,y);
  paint.setColor(ThemeSupport.text(getContext()));
  if(overflow){paint.setStyle(Paint.Style.FILL);for(int i=-1;i<=1;i++)c.drawCircle(x,y+i*size/8,size/32,paint);return;}
  paint.setStyle(Paint.Style.STROKE);paint.setStrokeCap(Paint.Cap.ROUND);paint.setStrokeWidth(size/24f);
  float arm=size/6f;c.drawLine(x-arm,y-arm,x+arm,y+arm,paint);c.drawLine(x-arm,y+arm,x+arm,y-arm,paint);
 }
}
