package com.plasticbuild.ripple;

import android.graphics.Rect;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Main-thread region ownership. Background work may only publish through its exact ticket. */
final class TranslationRegionEdits {
    static final class Ticket {
        final long revision;
        final ScreenTranslator.Region base, selected;
        final Rect paintBox, captureBox;
        final String source, target;
        Ticket(long revision, ScreenTranslator.Region base, ScreenTranslator.Region selected, String source, String target) {
            this.revision=revision;this.base=base;this.selected=selected;this.source=source;this.target=target;
            paintBox=new Rect(selected.box);captureBox=new Rect(selected.captureBox);
        }
    }
    private List<ScreenTranslator.Region> owner;
    private String source, target;
    private boolean online;
    private volatile long revision;
    private final Map<ScreenTranslator.Region,ScreenTranslator.Region> changes=new IdentityHashMap<>();
    void observe(List<ScreenTranslator.Region> regions,String source,String target,boolean online) {
        if(owner==regions && java.util.Objects.equals(this.source,source) && java.util.Objects.equals(this.target,target) && this.online==online)return;
        cancel();owner=regions;this.source=source;this.target=target;this.online=online;changes.clear();
    }
    void cancel(){revision++;}
    void clear(){cancel();owner=null;changes.clear();}
    Ticket begin(ScreenTranslator.Region selected) {
        if(owner==null)return null;
        for(ScreenTranslator.Region base:owner)if(changes.getOrDefault(base,base)==selected)
            return new Ticket(++revision,base,selected,source,target);
        return null;
    }
    boolean current(Ticket ticket){return ticket!=null && ticket.revision==revision;}
    boolean accept(Ticket ticket,ScreenTranslator.Region replacement) {
        if(!current(ticket)||owner==null||replacement==null||!ticket.paintBox.equals(replacement.box)||!ticket.captureBox.equals(replacement.captureBox))return false;
        for(ScreenTranslator.Region base:owner)if(base==ticket.base && changes.getOrDefault(base,base)==ticket.selected){changes.put(base,replacement);cancel();return true;}
        return false;
    }
    List<ScreenTranslator.Region> view(List<ScreenTranslator.Region> regions) {
        List<ScreenTranslator.Region> result=new ArrayList<>(regions.size());
        for(ScreenTranslator.Region region:regions)result.add(regions==owner?changes.getOrDefault(region,region):region);
        return result;
    }
    static Rect cropBounds(Ticket ticket,int width,int height) {
        Rect bounds=new Rect(ticket.captureBox);
        if(!bounds.intersect(0,0,width,height)||bounds.isEmpty())throw new IllegalArgumentException("This region is outside the captured image.");
        return bounds;
    }
}
