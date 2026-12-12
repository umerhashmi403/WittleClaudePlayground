package app.settingsgate;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Blocked sites. Opened from the main screen, anyone can add a site. Opened from Admin options
 * (right after the password), each site also has an Unblock button.
 */
public class SitesActivity extends Activity {
    static final String EXTRA_ADMIN = "admin";

    private boolean admin;
    private LinearLayout list;
    private TextView browsers;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        admin = getIntent().getBooleanExtra(EXTRA_ADMIN, false)
                && Gate.consumeAdminAuthorization();
        if (admin) {
            getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE,
                    WindowManager.LayoutParams.FLAG_SECURE);
        }
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText(admin ? "Blocked sites (password)" : "Blocked sites");
        title.setTextAppearance(android.R.style.TextAppearance_Large);
        root.addView(title);

        TextView help = new TextView(this);
        help.setId(R.id.sitesMode);
        help.setText((admin
                ? "Unblock removes a site from the list. "
                : "Anyone can block a site. Unblocking one needs the password (Admin options › "
                        + "Blocked sites). ")
                + "Chrome shows its own \"blocked\" page instead of the site. A site blocks its "
                + "subdomains too (www., m.), and a path (example.com/shorts) blocks just that part. "
                + "While any site is blocked, every other browser is paused, Samsung Internet "
                + "included, and Settings Gate's always-on VPN stops every other app from reaching "
                + "it by name (paths are Chrome's alone).");
        help.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(help);

        EditText field = new EditText(this);
        field.setId(R.id.sitesNew);
        field.setHint("a site, like example.com");
        field.setContentDescription("new site");
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        field.setSingleLine(true);
        root.addView(field);

        Button add = new Button(this);
        add.setId(R.id.sitesAdd);
        add.setText("Block");
        add.setOnClickListener(v -> confirmAdd(field));
        root.addView(add);

        list = new LinearLayout(this);
        list.setId(R.id.sitesList);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(list);

        browsers = new TextView(this);
        browsers.setPadding(0, pad / 2, 0, 0);
        root.addView(browsers);

        setContentView(scroll);
        build();
    }

    @Override
    protected void onPause() {
        super.onPause();
        // Like Admin options: the password-holder view doesn't outlive leaving it.
        if (admin) finish();
    }

    private void build() {
        list.removeAllViews();
        if (!Gate.isDeviceOwner(this) || !Gate.hasPassword(this)) {
            TextView t = new TextView(this);
            t.setText("Blocking sites works once Settings Gate is set up and has a password.");
            list.addView(t);
            browsers.setText("");
            return;
        }
        List<String> sites = Sites.sites(this);
        TextView head = new TextView(this);
        head.setText(sites.isEmpty() ? "No sites blocked." : "Blocked (" + sites.size() + "):");
        list.addView(head);
        int pad = (int) (4 * getResources().getDisplayMetrics().density);
        for (String s : sites) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, pad, 0, pad);
            TextView name = new TextView(this);
            name.setText(s);
            name.setTextAppearance(android.R.style.TextAppearance_Medium);
            name.setLayoutParams(new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(name);
            if (admin) {
                Button un = new Button(this);
                un.setText("Unblock");
                un.setContentDescription("unblock " + s);
                un.setOnClickListener(v -> {
                    Sites.remove(this, s);
                    toast(s + " unblocked.");
                    build();
                });
                row.addView(un);
            }
            list.addView(row);
        }
        StringBuilder b = new StringBuilder();
        if (!Gate.isInstalled(this, Sites.CHROME)) {
            b.append("Chrome isn't installed, so nothing is blocked in a browser.\n");
        }
        List<String> paused = new ArrayList<>();
        for (String p : Sites.pausedBrowsers(this)) paused.add(Limits.label(this, p));
        if (!sites.isEmpty()) {
            b.append(paused.isEmpty() ? "No other browser to pause." : "Paused browsers: " + String.join(", ", paused) + ".");
            b.append("\nOther apps: ").append(SiteVpn.running != null ? "filtered by the VPN." : "VPN starting…");
        }
        browsers.setText(b.toString().trim());
    }

    private void confirmAdd(EditText field) {
        String text = field.getText().toString();
        List<String> parsed = Sites.parse(text);
        if (parsed.isEmpty() || Sites.hasInvalid(text)) {
            toast("Type a site like example.com (several: separate them with spaces).");
            return;
        }
        List<String> fresh = new ArrayList<>(parsed);
        fresh.removeAll(Sites.sites(this));
        if (fresh.isEmpty()) {
            toast("Already blocked.");
            return;
        }
        if (admin) {
            add(field, fresh);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Block " + String.join(", ", fresh) + "?")
                .setMessage("Only the password holder can unblock "
                        + (fresh.size() == 1 ? "it." : "them."))
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Block", (d, w) -> add(field, fresh))
                .show();
    }

    private void add(EditText field, List<String> sites) {
        List<String> added = Sites.add(this, sites);
        field.setText("");
        toast(added.isEmpty() ? "Already blocked." : "Blocked: " + String.join(", ", added) + ".");
        build();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
