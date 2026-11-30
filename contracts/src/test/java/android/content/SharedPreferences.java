package android.content;
public interface SharedPreferences {
 boolean getBoolean(String key,boolean value); int getInt(String key,int value); String getString(String key,String value); java.util.Set<String> getStringSet(String key,java.util.Set<String> value); Editor edit();
 interface Editor { Editor putBoolean(String key,boolean value); Editor putInt(String key,int value); Editor putString(String key,String value); Editor putStringSet(String key,java.util.Set<String> value); void apply(); boolean commit(); }
}