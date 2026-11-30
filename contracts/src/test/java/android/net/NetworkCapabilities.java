package android.net;
public class NetworkCapabilities {
 public static final int TRANSPORT_WIFI=1,TRANSPORT_ETHERNET=3,NET_CAPABILITY_INTERNET=12,NET_CAPABILITY_VALIDATED=16;
 public int transport=TRANSPORT_WIFI; public boolean internet=true,validated=true;
 public boolean hasTransport(int value){return value==transport;}
 public boolean hasCapability(int value){return (value==NET_CAPABILITY_INTERNET&&internet)||(value==NET_CAPABILITY_VALIDATED&&validated);}
}
