package com.plasticbuild.ripple.formula;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import javax.net.ssl.HttpsURLConnection;

/** Only fixed public model data URLs; no capture, recognized text, cookies or credentials. */
public final class FormulaDownloader implements FormulaModelStore.Downloader {
    public static final class HttpStatus extends IOException {
        public final int status;
        HttpStatus(int status){super("Model download HTTP "+status);this.status=status;}
    }
    @Override public FormulaModelStore.Download open(FormulaModelPack.FilePin pin,FormulaCancellation cancellation)throws IOException {
        URI uri=pin.url();
        for(int redirects=0;redirects<=5;redirects++){
            cancellation.check();safe(uri);
            HttpsURLConnection connection=(HttpsURLConnection)uri.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);connection.setUseCaches(false);connection.setAllowUserInteraction(false);
            connection.setConnectTimeout(20_000);connection.setReadTimeout(20_000);
            connection.setRequestProperty("User-Agent","Ripple-optional-formula-model/1");
            connection.setRequestProperty("Accept-Encoding","identity");
            connection.setRequestProperty("Cookie","");connection.setRequestProperty("Authorization","");connection.setRequestProperty("Referer","");
            Closeable registration=cancellation.onCancel(connection::disconnect);
            boolean handedOff=false;
            try{
                int code=connection.getResponseCode();cancellation.check();
                if(code==301||code==302||code==303||code==307||code==308){
                    String next=connection.getHeaderField("Location");if(next==null)throw new FormulaFailure(FormulaFailure.Code.HTTP);
                    uri=uri.resolve(next);continue;
                }
                if(code!=200)throw new HttpStatus(code);
                InputStream stream=connection.getInputStream();handedOff=true;
                return new FormulaModelStore.Download(){
                    public InputStream input(){return stream;}
                    public long contentLength(){return connection.getContentLengthLong();}
                    public void close()throws IOException{try{stream.close();}finally{registration.close();connection.disconnect();}}
                };
            }finally{if(!handedOff){registration.close();connection.disconnect();}}
        }
        throw new FormulaFailure(FormulaFailure.Code.HTTP);
    }
    private static void safe(URI uri)throws IOException {
        String host=uri.getHost();
        if(!"https".equals(uri.getScheme())||host==null||uri.getRawUserInfo()!=null||uri.getRawFragment()!=null||(uri.getPort()!=-1&&uri.getPort()!=443))
            throw new FormulaFailure(FormulaFailure.Code.HTTP);
        host=host.toLowerCase(java.util.Locale.ROOT);
        if(!(host.equals("huggingface.co")||host.endsWith(".huggingface.co")||host.endsWith(".hf.co")))throw new FormulaFailure(FormulaFailure.Code.HTTP);
        InetAddress[] addresses=InetAddress.getAllByName(host);
        if(addresses.length==0)throw new FormulaFailure(FormulaFailure.Code.HTTP);
        for(InetAddress address:addresses)if(address.isAnyLocalAddress()||address.isLoopbackAddress()||address.isLinkLocalAddress()||address.isSiteLocalAddress()||address.isMulticastAddress())
            throw new FormulaFailure(FormulaFailure.Code.HTTP);
    }
}
