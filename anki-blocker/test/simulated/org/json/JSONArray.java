package org.json;
public class JSONArray {
    private final String[] values;
    public JSONArray(String text){values=text.substring(1,text.length()-1).split(",");}
    public int getInt(int k){return Integer.parseInt(values[k]);}
    public String getString(int k){return values[k];}
}
