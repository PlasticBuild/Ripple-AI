package com.plasticbuild.ripple;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Paint;
import android.view.View;

public final class ThemeSupport {
    public static boolean isDarkConfiguration(Configuration c) {
        return (c.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }
    public static boolean isDark(Context c) { return AppearancePreferences.isDark(c,c!=null&&isDarkConfiguration(c.getResources().getConfiguration())); }
    public static boolean isOledBlack(Context c) { return isDark(c)&&AppearancePreferences.oledBlack(c); }
    public static int fullTheme(Context c) {
        return isDark(c) ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar;
    }
    public static int dialogTheme(Context c) {
        return isDark(c) ? android.R.style.Theme_Material_Dialog_Alert : android.R.style.Theme_Material_Light_Dialog_Alert;
    }
    private static Context app;
    public static void initialize(Context c){app=c.getApplicationContext();}
    public static int accent(Context c){
        int device=deviceAccent(c);
        switch(InterfaceTheme.current(c)){
            case PRISMATIC: return device;
            case MINERAL: return mix(device,secondaryAccent(c),.18f);
            default: return device;
        }
    }
    private static int deviceAccent(Context c){
        if(!AppearancePreferences.materialYou(c))return AppearanceColors.primary(AppearancePreferences.customAccent(c),isDark(c));
        if(c!=null && android.os.Build.VERSION.SDK_INT>=34){try{return c.getColor(isDark(c)?android.R.color.system_primary_dark:android.R.color.system_primary_light);}catch(android.content.res.Resources.NotFoundException ignored){}}
        if(c!=null && android.os.Build.VERSION.SDK_INT>=31){try{return c.getColor(isDark(c)?android.R.color.system_accent1_200:android.R.color.system_accent1_600);}catch(android.content.res.Resources.NotFoundException ignored){}}
        return isDark(c)?0xffa8d8fa:0xff2d6586;
    }
    private static int surface(Context c){
        if(isOledBlack(c))return 0xff000000;
        if(!AppearancePreferences.materialYou(c))return AppearanceColors.surface(AppearancePreferences.customAccent(c),isDark(c));
        if(c!=null && android.os.Build.VERSION.SDK_INT>=31){try{return c.getColor(isDark(c)?android.R.color.system_neutral1_900:android.R.color.system_neutral1_50);}catch(android.content.res.Resources.NotFoundException ignored){}}
        return isDark(c)?0xff17232e:0xfff3faff;
    }
    private static int tone(Context c,int resource,int fallback){
        if(c!=null&&AppearancePreferences.materialYou(c)&&android.os.Build.VERSION.SDK_INT>=31){try{return c.getColor(resource);}catch(android.content.res.Resources.NotFoundException ignored){}}
        return fallback;
    }
    public static int secondaryAccent(Context c){
        if(!AppearancePreferences.materialYou(c))return AppearanceColors.secondary(AppearancePreferences.customAccent(c),isDark(c));
        int resource=android.os.Build.VERSION.SDK_INT>=34?(isDark(c)?android.R.color.system_secondary_dark:android.R.color.system_secondary_light):(isDark(c)?android.R.color.system_accent2_200:android.R.color.system_accent2_600);
        return tone(c,resource,isDark(c)?0xffb3c8d8:0xff486477);
    }
    public static int tertiaryAccent(Context c){
        if(!AppearancePreferences.materialYou(c))return AppearanceColors.tertiary(AppearancePreferences.customAccent(c),isDark(c));
        int resource=android.os.Build.VERSION.SDK_INT>=34?(isDark(c)?android.R.color.system_tertiary_dark:android.R.color.system_tertiary_light):(isDark(c)?android.R.color.system_accent3_200:android.R.color.system_accent3_600);
        return tone(c,resource,isDark(c)?0xffc7bdff:0xff6657aa);
    }
    private static int lightNeutral(Context c){return tone(c,android.R.color.system_neutral1_0,0xffffffff);}
    private static int darkNeutral(Context c){return tone(c,android.R.color.system_neutral1_1000,0xff000000);}
    private static int secondarySurface(Context c){return AppearancePreferences.materialYou(c)?tone(c,isDark(c)?android.R.color.system_neutral2_800:android.R.color.system_neutral2_100,isDark(c)?0xff292d30:0xffebe6de):AppearanceColors.secondarySurface(AppearancePreferences.customAccent(c),isDark(c));}
    public static int mix(int a,int b,float t){return android.graphics.Color.rgb(Math.round(android.graphics.Color.red(a)*(1-t)+android.graphics.Color.red(b)*t),Math.round(android.graphics.Color.green(a)*(1-t)+android.graphics.Color.green(b)*t),Math.round(android.graphics.Color.blue(a)*(1-t)+android.graphics.Color.blue(b)*t));}
    public static int copyGlass(Context c) {
        if(isOledBlack(c))return 0xff000000;
        switch(InterfaceTheme.current(c)){
            case PRISMATIC: return (mix(surface(c),accent(c),.075f)&0xffffff)|0xe0000000;
            case MINERAL: return secondarySurface(c)|0xff000000;
            case GRAPHITE: return surface(c)|0xff000000;
            case PAPER: return mix(surface(c),secondarySurface(c),.12f)|0xff000000;
            case STUDIO: return mix(surface(c),secondarySurface(c),.32f)|0xff000000;
            default:return (mix(surface(c),accent(c),isDark(c)?.16f:.12f)&0xffffff)|0xb3000000;
        }
    }
    public static int glassTop(Context c){
        if(isOledBlack(c))return 0xff000000;
        if(InterfaceTheme.current(c)==ThemeStyle.MINERAL||InterfaceTheme.current(c)==ThemeStyle.STUDIO)return copyGlass(c);
        if(InterfaceTheme.current(c)==ThemeStyle.GRAPHITE)return copyGlass(c);
        if(InterfaceTheme.current(c)==ThemeStyle.PAPER)return mix(copyGlass(c),lightNeutral(c),isDark(c)?.025f:.05f)|0xff000000;
        if(InterfaceTheme.current(c)==ThemeStyle.PRISMATIC)return (mix(copyGlass(c),lightNeutral(c),isDark(c)?.055f:.30f)&0xffffff)|0xe9000000;
        return (mix(copyGlass(c),accent(c),.18f)&0xffffff)|0xc5000000;
    }
    public static int glassBottom(Context c){
        if(isOledBlack(c))return 0xff000000;
        if(InterfaceTheme.current(c)==ThemeStyle.MINERAL||InterfaceTheme.current(c)==ThemeStyle.STUDIO)return copyGlass(c);
        if(InterfaceTheme.current(c)==ThemeStyle.GRAPHITE)return copyGlass(c);
        if(InterfaceTheme.current(c)==ThemeStyle.PAPER)return mix(copyGlass(c),darkNeutral(c),.015f)|0xff000000;
        if(InterfaceTheme.current(c)==ThemeStyle.PRISMATIC)return (mix(copyGlass(c),isDark(c)?darkNeutral(c):secondarySurface(c),.12f)&0xffffff)|0xd9000000;
        return (copyGlass(c)&0xffffff)|0x99000000;
    }
    /** Same five gradient stops as before, without a temporary array per stop. */
    public static long gradientColor(int index) {
        int a=accent(app), color;
        switch(index%4) {
            case 0: color=mix(a,0xffffffff,.50f); break;
            case 1: color=mix(a,0xffffffff,.85f); break;
            case 2: color=mix(a,0xffffffff,.20f); break;
            case 3: color=mix(a,0xffffffff,.65f); break;
            default: throw new IllegalArgumentException("Negative gradient index");
        }
        return ((long)color&0xffffffffL)<<32;
    }
    public static int glassOutline(Context c) {
        switch(InterfaceTheme.current(c)){
            case PRISMATIC:return (mix(lightNeutral(c),secondaryAccent(c),isDark(c)?.35f:.08f)&0xffffff)|(isDark(c)?0x6d000000:0xb8000000);
            case MINERAL:return AppearancePreferences.materialYou(c)?tone(c,isDark(c)?android.R.color.system_neutral2_600:android.R.color.system_neutral2_300,isDark(c)?0xff606563:0xffb6b0a6):AppearanceColors.outline(AppearancePreferences.customAccent(c),isDark(c));
            case GRAPHITE:return structuralOutline(mix(copyGlass(c),isDark(c)?lightNeutral(c):darkNeutral(c),.42f),copyGlass(c),text(c));
            case PAPER:return mix(copyGlass(c),accent(c),.38f)|0xff000000;
            default:return isDark(c)?0x38ffffff:0x88ffffff;
        }
    }
    /** Opaque structural keyline, at least 3:1 against its actual opaque body.
     * Pure RGB math keeps the same resolver available to native and Compose materials. */
    public static int structuralOutline(int preferred,int body,int neutral){
        int background=body|0xff000000,candidate=preferred|0xff000000,fallback=neutral|0xff000000;
        if(structuralContrast(candidate,background)>=3.0)return candidate;
        if(structuralContrast(fallback,background)>=3.0)return fallback;
        return structuralContrast(0xff000000,background)>=structuralContrast(0xffffffff,background)?0xff000000:0xffffffff;
    }
    private static double structuralContrast(int a,int b){
        double x=structuralLuminance(a),y=structuralLuminance(b);
        return (Math.max(x,y)+.05)/(Math.min(x,y)+.05);
    }
    private static double structuralLuminance(int color){
        return .2126*linearChannel((color>>>16)&255)+.7152*linearChannel((color>>>8)&255)+.0722*linearChannel(color&255);
    }
    private static double linearChannel(int channel){
        double value=channel/255.0;
        return value<=.04045?value/12.92:Math.pow((value+.055)/1.055,2.4);
    }
    public static boolean opaqueMaterial(Context c){ThemeStyle s=InterfaceTheme.current(c);return s==ThemeStyle.MINERAL||s==ThemeStyle.GRAPHITE||s==ThemeStyle.PAPER||s==ThemeStyle.STUDIO;}
    public static int glassHighlight(Context c){return (lightNeutral(c)&0xffffff)|(opaqueMaterial(c)?0:isDark(c)?0x80000000:0xe6000000);}
    public static int glassShade(Context c){return (darkNeutral(c)&0xffffff)|(opaqueMaterial(c)?0:isDark(c)?0x66000000:0x33000000);}
    /** Legacy optical names; rim hues follow the effective secondary and tertiary accents. */
    public static int rimCyan(Context c){return InterfaceTheme.current(c)==ThemeStyle.PRISMATIC?(secondaryAccent(c)&0xffffff)|0x99000000:glassOutline(c);}
    public static int rimViolet(Context c){return InterfaceTheme.current(c)==ThemeStyle.PRISMATIC?(tertiaryAccent(c)&0xffffff)|0x80000000:glassOutline(c);}
    public static int canvasColor(Context c){
        if(isOledBlack(c))return 0xff000000;
        switch(InterfaceTheme.current(c)){
            case PRISMATIC:return isDark(c)?mix(surface(c),darkNeutral(c),.25f):surface(c);
            case MINERAL:return surface(c);
            case GRAPHITE:return surface(c)|0xff000000;
            case PAPER:return mix(surface(c),secondarySurface(c),.32f)|0xff000000;
            default:return surface(c);
        }
    }
    public static boolean allowsBlur(Context c){return !isOledBlack(c)&&!opaqueMaterial(c);}
    public static float cornerRadius(Context c,float requestedPixels){float density=c.getResources().getDisplayMetrics().density;return InterfaceTheme.cornerRadiusDp(InterfaceTheme.current(c),requestedPixels/density)*density;}
    public static long composeGlassOutline(Context c) { return ((long)glassOutline(c)&0xffffffffL)<<32; }
    public static long composeGlassTop(Context c){return ((long)glassTop(c)&0xffffffffL)<<32;}
    public static long composeGlassBottom(Context c){return ((long)glassBottom(c)&0xffffffffL)<<32;}
    /** Shared quiet action treatment for Copy and the selected translation panel. */
    public static void textAction(android.widget.Button button, boolean primary) {
        Context context=button.getContext();
        int ink=text(context);
        button.setTextColor(ink);
        button.setTypeface(android.graphics.Typeface.create("sans-serif-medium",0));
        android.graphics.drawable.GradientDrawable face=new android.graphics.drawable.GradientDrawable();
        float radius=cornerRadius(context,16*context.getResources().getDisplayMetrics().density);
        face.setCornerRadius(radius);
        face.setColor(primary ? (accent(context)&0xffffff)|0x24000000 : 0);
        android.graphics.drawable.GradientDrawable mask=new android.graphics.drawable.GradientDrawable();
        mask.setCornerRadius(radius);
        mask.setColor(android.graphics.Color.WHITE);
        button.setBackground(new android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf((ink&0xffffff)|0x24000000),face,mask));
    }
    public static android.widget.Button menuButton(Context c,Runnable action){return new CloseButton(c,action,true);}
    public static long composeText(Configuration c){return ((long)(AppearancePreferences.isDark(app,isDarkConfiguration(c))?0xfff5f5f7:0xff18191c)&0xffffffffL)<<32;}
    public static android.graphics.drawable.GradientDrawable glassDrawable(Context c){
        float density=c.getResources().getDisplayMetrics().density;
        android.graphics.drawable.GradientDrawable d=InterfaceTheme.current(c)==ThemeStyle.PRISMATIC?new PrismaticDrawable(c):new android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TL_BR,new int[]{glassTop(c),copyGlass(c),glassBottom(c)});
        d.setStroke(Math.max(1,(int)density),glassOutline(c));d.setCornerRadius(cornerRadius(c,24*density));return d;
    }
    public static android.widget.Button closeButton(Context c,Runnable close){
        return new CloseButton(c,close);
    }
    public static int controlTop(Context c){float d=c.getResources().getDisplayMetrics().density;int id=c.getResources().getIdentifier("status_bar_height","dimen","android");return (id==0?Math.round(24*d):c.getResources().getDimensionPixelSize(id))+Math.round(16*d);}
    public static int settingsText(Context c) { return SettingsWindow.textColor(c); }
    private static boolean settingsContext(Context c) {
        while (c instanceof android.content.ContextWrapper) {
            if (c instanceof com.plasticbuild.ripple.MainActivity) return true;
            Context base=((android.content.ContextWrapper)c).getBaseContext();
            if(base==c)break;
            c=base;
        }
        return false;
    }
    public static int text(Context c) { return settingsContext(c) ? settingsText(c) : isDark(c) ? 0xfff5f5f7 : 0xff18191c; }
    public static int selection(Context c){return (accent(c)&0xffffff)|0x80000000;}
    public static void applyWebTheme(android.webkit.WebView view) {
        if(view==null)return;
        boolean dark=isDark(view.getContext());
        view.setBackgroundColor(isOledBlack(view.getContext()) ? 0xff000000 : dark ? 0xff121212 : 0xffffffff);
        if(android.os.Build.VERSION.SDK_INT>=33)view.getSettings().setAlgorithmicDarkeningAllowed(dark);
        else view.getSettings().setForceDark(dark ? android.webkit.WebSettings.FORCE_DARK_ON : android.webkit.WebSettings.FORCE_DARK_OFF);
    }
    public static void applyCopyTheme(View view, Paint background, Paint text, Paint handle, Paint selection) {
        boolean dark=isDark(view.getContext());
        background.setColor(copyGlass(view.getContext()));
        text.setColor(dark ? 0xfff5f5f7 : 0xff18191c);
        handle.setColor(accent(view.getContext()));
        selection.setColor(selection(view.getContext()));
    }
    /** Static edge lighting; no bitmap sampling, physical refraction or idle animation. */
    private static final class PrismaticDrawable extends android.graphics.drawable.GradientDrawable {
        private final Paint rim=new Paint(Paint.ANTI_ALIAS_FLAG),underside=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float stroke;
        private final int highlight,cyan,violet,shade;
        PrismaticDrawable(Context c){
            super(Orientation.TL_BR,new int[]{glassTop(c),copyGlass(c),glassBottom(c)});
            stroke=Math.max(1,c.getResources().getDisplayMetrics().density);
            highlight=glassHighlight(c);cyan=rimCyan(c);violet=rimViolet(c);shade=glassShade(c);
            rim.setStyle(Paint.Style.STROKE);rim.setStrokeWidth(stroke);
            underside.setStyle(Paint.Style.STROKE);underside.setStrokeWidth(stroke);
        }
        @Override protected void onBoundsChange(android.graphics.Rect bounds){
            super.onBoundsChange(bounds);
            if(bounds.isEmpty())return;
            rim.setShader(new android.graphics.LinearGradient(bounds.left,bounds.top,bounds.right,bounds.bottom,
                new int[]{highlight,highlight&0xffffff,cyan&0xffffff,cyan,violet&0xffffff,violet},new float[]{0,.34f,.64f,.76f,.87f,1},android.graphics.Shader.TileMode.CLAMP));
            underside.setShader(new android.graphics.LinearGradient(bounds.left,bounds.top,bounds.left,bounds.bottom,
                new int[]{0x00000000,0x00000000,shade},new float[]{0,.65f,1},android.graphics.Shader.TileMode.CLAMP));
        }
        @Override public void draw(android.graphics.Canvas canvas){
            super.draw(canvas);android.graphics.Rect b=getBounds();if(b.isEmpty())return;
            float inset=stroke*.75f,radius=Math.max(0,getCornerRadius()-inset);
            rim.setAlpha(getAlpha());underside.setAlpha(getAlpha());
            canvas.drawRoundRect(b.left+inset,b.top+inset,b.right-inset,b.bottom-inset,radius,radius,rim);
            float inner=inset+stroke;
            canvas.drawRoundRect(b.left+inner,b.top+inner,b.right-inner,b.bottom-inner,Math.max(0,radius-stroke),Math.max(0,radius-stroke),underside);
        }
    }
}
