package com.plasticbuild.ripple.formula;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Arrays;

/** Separable antialiased bicubic(a=-0.5),8-bit intermediate, fixed384 output. No full crop bitmap. */
public final class FormulaBicubic {
    private static final int SIDE=384, BITS=22, ONE=1<<BITS, ROUND=1<<(BITS-1);
    public interface Rows { void read(int row,int[] argb)throws FormulaFailure; }
    interface Pixels { void write(int x,int y,int red,int green,int blue); }
    private FormulaBicubic(){ }
    public static FloatBuffer normalize(Rows source,int width,int height,FormulaCancellation cancellation)throws FormulaFailure {
        FloatBuffer out=ByteBuffer.allocateDirect(FormulaTensor.FLOATS*4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        try{
            resample(source,width,height,cancellation,(x,y,r,g,b)->{
                int pixel=y*SIDE+x;
                out.put(pixel,r/127.5f-1f);out.put(FormulaTensor.PIXELS+pixel,g/127.5f-1f);out.put(2*FormulaTensor.PIXELS+pixel,b/127.5f-1f);
            });return out;
        }catch(FormulaFailure|RuntimeException|Error failure){FormulaTensor.wipe(out);throw failure;}
    }
    static void resample(Rows source,int width,int height,FormulaCancellation cancellation,Pixels output)throws FormulaFailure {
        if(width<1||height<1||width>32768||height>32768)throw new FormulaFailure(FormulaFailure.Code.MODEL_CONTRACT);
        Axis horizontal=new Axis(width),vertical=new Axis(height);
        int maxRows=1;for(int[] weights:vertical.weights)maxRows=Math.max(maxRows,weights.length);
        int[] sourceRow=new int[width],cacheIds=new int[maxRows];Arrays.fill(cacheIds,-1);
        int[][] cache=new int[maxRows][];
        try{
            for(int y=0;y<SIDE;y++){
                cancellation.check();int start=vertical.starts[y];int[] weights=vertical.weights[y];
                for(int k=0;k<weights.length;k++){
                    int row=start+k,slot=row%maxRows;
                    if(cacheIds[slot]==row)continue;
                    cancellation.check();source.read(row,sourceRow);
                    if(cache[slot]==null)cache[slot]=new int[SIDE];
                    for(int x=0;x<SIDE;x++){
                        long red=ROUND,green=ROUND,blue=ROUND;int from=horizontal.starts[x];int[] w=horizontal.weights[x];
                        for(int i=0;i<w.length;i++){
                            int value=sourceRow[from+i],a=value>>>24;
                            int r=white((value>>>16)&255,a),g=white((value>>>8)&255,a),b=white(value&255,a);
                            red+=(long)r*w[i];green+=(long)g*w[i];blue+=(long)b*w[i];
                        }
                        cache[slot][x]=0xff000000|clamp(red>>BITS)<<16|clamp(green>>BITS)<<8|clamp(blue>>BITS);
                    }
                    cacheIds[slot]=row;
                }
                for(int x=0;x<SIDE;x++){
                    long red=ROUND,green=ROUND,blue=ROUND;
                    for(int k=0;k<weights.length;k++){
                        int value=cache[(start+k)%maxRows][x],w=weights[k];
                        red+=(long)((value>>>16)&255)*w;green+=(long)((value>>>8)&255)*w;blue+=(long)(value&255)*w;
                    }
                    output.write(x,y,clamp(red>>BITS),clamp(green>>BITS),clamp(blue>>BITS));
                }
            }
        }finally{Arrays.fill(sourceRow,0);Arrays.fill(cacheIds,-1);for(int[] row:cache)if(row!=null)Arrays.fill(row,0);}
    }
    private static int white(int value,int alpha){return (value*alpha+255*(255-alpha)+127)/255;}
    private static int clamp(long value){return (int)Math.max(0,Math.min(255,value));}
    private static double kernel(double x){
        x=Math.abs(x);if(x<1)return ((1.5*x-2.5)*x)*x+1;
        if(x<2)return ((-.5*x+2.5)*x-4)*x+2;
        return 0;
    }
    private static final class Axis {
        final int[] starts=new int[SIDE];final int[][] weights=new int[SIDE][];
        Axis(int input){
            double scale=(double)input/SIDE,filterScale=Math.max(1,scale),support=2*filterScale;
            for(int out=0;out<SIDE;out++){
                double center=(out+.5)*scale;
                int from=Math.max(0,(int)(center-support+.5)),to=Math.min(input,(int)(center+support+.5));
                starts[out]=from;int count=to-from;weights[out]=new int[count];double sum=0;double[] raw=new double[count];
                for(int i=0;i<count;i++){raw[i]=kernel((from+i-center+.5)/filterScale);sum+=raw[i];}
                if(sum==0)throw new IllegalArgumentException("Bicubic weight sum");
                for(int i=0;i<count;i++){double value=raw[i]/sum*ONE;weights[out][i]=(int)(value+(value<0?-.5:.5));}
            }
        }
    }
}
