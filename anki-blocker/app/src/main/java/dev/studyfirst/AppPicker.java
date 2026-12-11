package dev.studyfirst;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.provider.Settings;
import android.telecom.TelecomManager;
import android.view.ViewGroup;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.CheckedTextView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.text.Editable;
import android.text.TextWatcher;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/** Filters only launchable applications, without QUERY_ALL_PACKAGES. */
final class AppPicker {
    private static final class App {
        final String label, pkg;
        App(String label, String pkg) { this.label = label; this.pkg = pkg; }
        @Override public String toString() { return label; }
    }

    private static List<App> candidates(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        Set<String> skip = new HashSet<>();
        skip.add(ctx.getPackageName());
        skip.add(Anki.PACKAGE);
        skip.add(Plan.SETTINGS_GATE);
        skip.add("com.android.settings");
        skip.add("com.android.systemui");
        skip.add("com.android.phone");
        skip.add("com.android.emergency");
        TelecomManager phones = ctx.getSystemService(TelecomManager.class);
        if (phones != null) skip.add(phones.getDefaultDialerPackage());
        for (Intent essential : new Intent[]{
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                new Intent(Settings.ACTION_SETTINGS), new Intent(Intent.ACTION_DIAL)}) {
            for (ResolveInfo r : pm.queryIntentActivities(essential, 0)) skip.add(r.activityInfo.packageName);
        }
        List<App> apps = new ArrayList<>();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        for (ResolveInfo r : pm.queryIntentActivities(launcher, 0)) {
            if (skip.add(r.activityInfo.packageName))
                apps.add(new App(r.loadLabel(pm).toString(), r.activityInfo.packageName));
        }
        apps.sort(Comparator.comparing(a -> a.label, String.CASE_INSENSITIVE_ORDER));
        return apps;
    }

    static AlertDialog dialog(Activity activity, Views views, Set<String> selected, Consumer<Set<String>> save) {
        List<App> apps = candidates(activity);
        Set<String> working = new HashSet<>(selected);
        working.removeIf(p -> apps.stream().noneMatch(a -> a.pkg.equals(p)));
        LinearLayout box = views.column();
        box.setPadding(views.dp(16), 0, views.dp(16), 0);
        EditText filter = new EditText(activity);
        filter.setHint("Find an app");
        filter.setSingleLine();
        box.addView(filter);
        ListView list = new ListView(activity);
        box.addView(list, new LinearLayout.LayoutParams(-1, views.dp(350)));
        ArrayAdapter<App> adapter = new ArrayAdapter<App>(activity,
                android.R.layout.simple_list_item_multiple_choice, new ArrayList<>(apps)) {
            @Override public View getView(int position, View old, ViewGroup parent) {
                CheckedTextView row = (CheckedTextView) super.getView(position, old, parent);
                App app = getItem(position);
                row.setChecked(working.contains(app.pkg));
                row.setContentDescription(app.label + ", " + app.pkg);
                return row;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((l, row, pos, id) -> {
            String pkg = adapter.getItem(pos).pkg;
            if (!working.add(pkg)) working.remove(pkg);
            adapter.notifyDataSetChanged();
        });
        filter.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            public void afterTextChanged(Editable s) {
                String search = s.toString().toLowerCase(Locale.ROOT);
                adapter.clear();
                for (App app : apps) {
                    if ((app.label + " " + app.pkg).toLowerCase(Locale.ROOT).contains(search)) adapter.add(app);
                }
            }
        });
        return new AlertDialog.Builder(activity).setTitle("Apps to pause").setView(box)
                .setPositiveButton("Use selection", (d, which) -> save.accept(working))
                .setNegativeButton("Cancel", null).create();
    }
}
