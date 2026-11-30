package android.net;
public class ConnectivityManager {
 public final Network active=new Network(); public final NetworkCapabilities caps=new NetworkCapabilities();
 public volatile NetworkCallback callback,lastCallback; public int reads,registrations,unregistrations,maxListeners;
 public static class NetworkCallback { public void onAvailable(Network n){} public void onCapabilitiesChanged(Network n,NetworkCapabilities c){} public void onLost(Network n){} }
 public synchronized Network getActiveNetwork(){reads++;return active;}
 public synchronized NetworkCapabilities getNetworkCapabilities(Network n){reads++;return caps;}
 public synchronized void registerDefaultNetworkCallback(NetworkCallback c){if(callback!=null)throw new AssertionError("duplicate callback");callback=c;lastCallback=c;registrations++;maxListeners=Math.max(maxListeners,1);}
 public synchronized void unregisterNetworkCallback(NetworkCallback c){if(callback!=c)throw new IllegalArgumentException("wrong callback");callback=null;unregistrations++;}
 public void transport(int value){caps.transport=value;NetworkCallback c=callback;if(c!=null)c.onCapabilitiesChanged(active,caps);}
 public void validated(boolean value){caps.validated=value;NetworkCallback c=callback;if(c!=null)c.onCapabilitiesChanged(active,caps);}
}
