package android.content;
public final class Context {
    private final SharedPreferences prefs = new SharedPreferences();
    public static final int MODE_PRIVATE = 0;
    public SharedPreferences getSharedPreferences(String s,int m){return prefs;}
}
