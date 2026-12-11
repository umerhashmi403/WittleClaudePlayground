package android.database;
public class Cursor implements AutoCloseable {
    final Object[][] rows;
    int i = -1;
    public Cursor(Object[]... rows){this.rows=rows;}
    public boolean moveToNext(){return ++i < rows.length;}
    public boolean moveToFirst(){ i=-1; return moveToNext(); }
    public int getInt(int k){return ((Number)rows[i][k]).intValue();}
    public long getLong(int k){return ((Number)rows[i][k]).longValue();}
    public String getString(int k){return (String)rows[i][k];}
    public void close(){}
}
