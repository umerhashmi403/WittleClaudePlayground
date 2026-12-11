package android.content;
import android.net.Uri;
import android.database.Cursor;
public abstract class ContentResolver {
    public abstract Cursor query(Uri uri,String[] fields,String selection,String[] args,String order);
    public abstract int update(Uri uri,ContentValues values,String selection,String[] args);
}
