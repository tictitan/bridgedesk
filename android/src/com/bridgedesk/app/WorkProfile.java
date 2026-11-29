package com.bridgedesk.app;

import android.content.Context;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.os.Process;
import android.os.UserHandle;
import android.os.UserManager;

import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * The Android work profile (the briefcase apps your employer manages). Aria runs in the personal
 * profile; Android lets it see work-profile notifications, open work apps, and read and drive their
 * screens with the accessibility service, unless the work profile's admin blocks that. It can never
 * read work apps' files or data directly.
 *
 * Off by default. When on, work content is offered to the on-device brain only, unless the user
 * also allows cloud brains, because company policy often forbids sending work data to outside AI.
 */
public final class WorkProfile {
    private WorkProfile() {}

    /** The work profile's user handle, or null when this phone has none. */
    public static UserHandle user(Context c) {
        try {
            UserManager um = c.getSystemService(UserManager.class);
            UserHandle me = Process.myUserHandle();
            for (UserHandle u : um.getUserProfiles()) if (!u.equals(me)) return u;
        } catch (Exception ignored) {}
        return null;
    }

    public static boolean present(Context c) { return user(c) != null; }

    public static boolean isWork(UserHandle u) { return u != null && !u.equals(Process.myUserHandle()); }

    /** May this turn see work content? (switch on, and either cloud allowed or the turn runs on the phone's own model) */
    public static boolean allowedNow(Context c, Store st) {
        if (!st.allowWork()) return false;
        return !st.workOnDevice() || LocalLlm.shouldUse(c, st);
    }

    /** Why work content is hidden right now, for the model to tell the user. */
    public static String hiddenReason(Context c, Store st) {
        if (!st.allowWork()) return "Work profile access is off (Aria → ⚙ → Assistant → Work profile).";
        return "Work content stays on the phone: switch the brain to Offline, or allow cloud brains for work in ⚙ → Assistant → Work profile.";
    }

    static List<LauncherActivityInfo> apps(Context c) {
        UserHandle w = user(c);
        if (w == null) return Collections.emptyList();
        try { return c.getSystemService(LauncherApps.class).getActivityList(null, w); }
        catch (Exception e) { return Collections.emptyList(); }
    }

    static String listApps(Context c) {
        List<LauncherActivityInfo> a = apps(c);
        if (a.isEmpty()) return present(c) ? "the work profile is paused or its apps are hidden from other apps" : "this phone has no work profile";
        StringBuilder sb = new StringBuilder("Work apps: ");
        for (int i = 0; i < a.size(); i++) { if (i > 0) sb.append(", "); sb.append(a.get(i).getLabel()); }
        return sb.toString();
    }

    /** Best work-profile app for a name, or null. */
    static LauncherActivityInfo find(Context c, String name) {
        String want = name == null ? "" : name.toLowerCase(Locale.ROOT).replace("(work)", "").replace("work ", "").trim();
        if (want.isEmpty()) return null;
        LauncherActivityInfo best = null; int bestScore = 0;
        for (LauncherActivityInfo i : apps(c)) {
            String label = String.valueOf(i.getLabel()).toLowerCase(Locale.ROOT);
            String pkg = i.getComponentName().getPackageName().toLowerCase(Locale.ROOT);
            int s = label.equals(want) ? 4 : label.startsWith(want) ? 3 : label.contains(want) ? 2 : pkg.contains(want) ? 1 : 0;
            if (s > bestScore) { bestScore = s; best = i; }
        }
        return best;
    }

    static String open(Context c, LauncherActivityInfo app) {
        try {
            c.getSystemService(LauncherApps.class).startMainActivity(app.getComponentName(), app.getUser(), null, null);
            return "opened " + app.getLabel() + " (work)";
        } catch (Exception e) {
            return "the work profile didn't let Aria open " + app.getLabel() + " (" + e.getMessage() + "); is the work profile paused?";
        }
    }
}
