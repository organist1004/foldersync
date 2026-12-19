package com.jaewon.foldersync.sync;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.LocaleList;

import java.util.Locale;

/**
 * v2.2.2: UI language policy (2026-12-17 확정).
 *
 *  1. English is the default (res/values).
 *  2. A Korean system locale shows Korean (res/values-ko); every
 *     other system locale falls back to English.
 *  3. The user can override in the Settings tab's language
 *     setting —
 *     "system default / English / 한국어" — stored in the same
 *     SharedPreferences file AppState uses, and it wins over the
 *     system locale.
 *
 * Mechanics: {@link #wrap} builds a configuration context for the
 * resolved locale; activities and the watcher service install it
 * from attachBaseContext, so their own getString() calls resolve
 * in the chosen language. Code that only holds an application
 * context (engines, AppState defaults, the safety-net worker)
 * cannot rely on that — getApplicationContext() drops the wrapped
 * configuration — so it reads strings through {@link #get}, backed
 * by a static wrapped application context refreshed by
 * {@link #init} at every component entry point (activity/service
 * attachBaseContext, worker construction).
 */
public final class Lang {

    public static final String MODE_SYSTEM = "system";
    public static final String MODE_EN = "en";
    public static final String MODE_KO = "ko";

    private static final String PREFS = "state";
    private static final String KEY = "lang_mode";

    private static volatile Context sCtx;

    private Lang() {}

    /** The stored manual choice: "system" (default), "en" or "ko". */
    public static String mode(Context context) {
        SharedPreferences sp = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String m = sp.getString(KEY, MODE_SYSTEM);
        return (MODE_EN.equals(m) || MODE_KO.equals(m)) ? m : MODE_SYSTEM;
    }

    /** Manual choice first, then the system locale, then English. */
    public static Locale resolve(Context context) {
        String m = mode(context);
        if (MODE_KO.equals(m)) return Locale.KOREAN;
        if (MODE_EN.equals(m)) return Locale.ENGLISH;
        LocaleList system = Resources.getSystem().getConfiguration().getLocales();
        Locale first = system.isEmpty() ? null : system.get(0);
        return (first != null
                && Locale.KOREAN.getLanguage().equals(first.getLanguage()))
                ? Locale.KOREAN : Locale.ENGLISH;
    }

    /** A context whose resources resolve in the policy language. */
    public static Context wrap(Context base) {
        Locale locale = resolve(base);
        Configuration config =
                new Configuration(base.getResources().getConfiguration());
        config.setLocale(locale);
        config.setLocales(new LocaleList(locale));
        return base.createConfigurationContext(config);
    }

    /** Refreshes the static lookup context; call at entry points. */
    public static void init(Context base) {
        sCtx = wrap(base.getApplicationContext());
    }

    /** Localized string via the static context (see class doc). */
    public static String get(int resId, Object... args) {
        Context ctx = sCtx;
        if (ctx == null) return "";
        return args.length == 0
                ? ctx.getString(resId) : ctx.getString(resId, args);
    }

    /** Localized quantity string via the static context. */
    public static String quantity(int resId, int n) {
        Context ctx = sCtx;
        if (ctx == null) return "";
        return ctx.getResources().getQuantityString(resId, n, n);
    }
}
