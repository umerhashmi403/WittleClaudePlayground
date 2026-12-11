package android.content;
import java.util.*;
public final class SharedPreferences {
    private final Map<String,Object> map = new HashMap<>();
    public boolean getBoolean(String k,boolean d){return (boolean)map.getOrDefault(k,d);}
    public String getString(String k,String d){return (String)map.getOrDefault(k,d);}
    public long getLong(String k,long d){return (long)map.getOrDefault(k,d);}
    @SuppressWarnings("unchecked") public Set<String> getStringSet(String k,Set<String> d){return (Set<String>)map.getOrDefault(k,d);}
    public Editor edit(){return new Editor();}
    public class Editor {
        public Editor putBoolean(String k,boolean b){map.put(k,b);return this;}
        public Editor putString(String k,String b){map.put(k,b);return this;}
        public Editor putLong(String k,long b){map.put(k,b);return this;}
        public Editor putStringSet(String k,Set<String> b){map.put(k,b);return this;}
        public Editor remove(String k){map.remove(k);return this;}
        public void apply(){}
    }
}
