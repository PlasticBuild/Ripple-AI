package com.plasticbuild.ripple;

public final class OverlayNames {
    public static String normalized(String name){if(name==null)return null;name=name.trim();return name.length()==0?null:name;}
    public static String title(String custom,int screen,int orientation){
        String name=normalized(custom);if(name!=null)return name;
        String display=screen==1?"Outer screen":screen==2?"Inner screen":"Both screens";
        String direction=orientation==1?"Portrait":orientation==2?"Landscape":"Both orientations";
        return display+" · "+direction;
    }
}
