package dev.wittle.popupcloser.core;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Text / view-id matching for pop-up window controls. Kept strict on purpose: false positives click things. */
public final class Labels {
    private Labels() {}

    private static final Pattern CLOSE_EN = Pattern.compile(
            "^close( (the )?(window|app|button|pop-?up( view| window)?|pop up( view| window)?|floating window))?$");

    private static final Set<String> CLOSE_OTHER = new HashSet<>(Arrays.asList(
            "閉じる", "닫기", "关闭", "關閉", "cerrar", "fermer", "schließen", "schliessen", "chiudi", "fechar",
            "закрыть", "zamknij", "sluiten", "kapat", "đóng", "tutup", "बंद करें", "إغلاق", "סגור", "κλείσιμο",
            "stäng", "luk", "lukk", "sulje", "zavřít", "bezárás", "închide", "закрити", "ปิด"));

    private static final Set<String> CLOSE_ID_NAMES = new HashSet<>(Arrays.asList(
            "close", "close_window", "close_button", "close_btn", "btn_close", "button_close", "closewindow",
            "caption_close", "caption_close_button", "freeform_close", "popup_close", "pop_up_close"));

    /** Ids that only ever belong to a window caption (strong evidence of a pop-up/freeform window). */
    private static final Set<String> CAPTION_CONTROL_IDS = new HashSet<>(Arrays.asList(
            "close_window", "maximize_window", "minimize_window", "restore_window", "caption_close",
            "caption_close_button", "freeform_close", "popup_close", "pop_up_close", "maximize_button_view"));

    private static final Pattern CAPTION_ID = Pattern.compile(
            ".*(caption_handle|caption_bar|caption_container|decor_caption|desktop_mode_caption|app_handle|"
                    + "window_handle|handle_bar|popup_handle|pop_up_handle|freeform|multiwindow|multi_window).*");

    private static final Pattern CAPTION_DESC = Pattern.compile(
            ".*((pop-?up|pop up) (view|window)|freeform|floating window|app handle|window handle|app in pop).*");

    static String norm(String s) {
        if (s == null) return "";
        String n = s.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        while (n.endsWith(".")) n = n.substring(0, n.length() - 1).trim();
        return n;
    }

    public static boolean isCloseLabel(String s) {
        String n = norm(s);
        if (n.isEmpty()) return false;
        return CLOSE_EN.matcher(n).matches() || CLOSE_OTHER.contains(n);
    }

    /** "Close <app name>" (at most four words after "close"); only trusted on system-owned caption windows. */
    public static boolean isCloseAppLabel(String s) {
        String n = norm(s);
        if (!n.startsWith("close ") || n.startsWith("close all") || n.startsWith("closed")) return false;
        return n.split(" ").length <= 5;
    }

    public static boolean isCloseId(NodeSnap n) {
        return CLOSE_ID_NAMES.contains(n.idName().toLowerCase(Locale.ROOT));
    }

    /** Close id that comes from the system (framework, SystemUI, Samsung) rather than the app's own layout. */
    public static boolean isSystemCloseId(NodeSnap n) {
        String name = n.idName().toLowerCase(Locale.ROOT);
        if (CAPTION_CONTROL_IDS.contains(name) && name.contains("close")) return true;
        return isSystemIdPackage(n.idPackage()) && CLOSE_ID_NAMES.contains(name);
    }

    public static boolean isSystemIdPackage(String p) {
        return p.equals("android") || p.equals("com.android.systemui") || p.startsWith("com.samsung.android")
                || p.startsWith("com.sec.android") || p.equals("com.android.wm.shell");
    }

    public static boolean isCaptionControlId(NodeSnap n) {
        return CAPTION_CONTROL_IDS.contains(n.idName().toLowerCase(Locale.ROOT));
    }

    public static boolean isCaptionId(NodeSnap n) {
        String name = n.idName().toLowerCase(Locale.ROOT);
        if (name.isEmpty() || name.contains("closed_caption") || name.contains("subtitle")) return false;
        return CAPTION_ID.matcher(name).matches();
    }

    public static boolean isCaptionDesc(String desc) {
        String n = norm(desc);
        return !n.isEmpty() && CAPTION_DESC.matcher(n).matches();
    }

    /** A node that looks like the close control of a window. */
    public static boolean looksLikeClose(NodeSnap n) {
        return isCloseId(n) || isCloseLabel(n.desc) || isCloseLabel(n.text);
    }

    /** Custom accessibility action that closes, e.g. a caption exposing "Close" as an action. */
    public static NodeSnap.Action closeAction(NodeSnap n) {
        for (NodeSnap.Action a : n.actions) if (isCloseLabel(a.label)) return a;
        return null;
    }
}
