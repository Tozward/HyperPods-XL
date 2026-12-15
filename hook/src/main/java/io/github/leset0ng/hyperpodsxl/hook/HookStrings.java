package io.github.leset0ng.hyperpodsxl.hook;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.content.res.Resources;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/** Resolve module resources, never host resource IDs, using the host's current language. */
final class HookStrings {
    /**
     * createPackageContext + createConfigurationContext cross the PackageManager on every call,
     * and host commands resolve the same handful of strings repeatedly. Cache the resolved module
     * Resources per host context and configuration; a configuration change replaces the entry.
     */
    private static final Map<Context, Cached> CACHE = Collections.synchronizedMap(new WeakHashMap<>());

    private static final class Cached {
        final LocaleKey locale;
        final int uiMode, orientation, densityDpi, smallestWidthDp, screenWidthDp;
        final Resources resources;

        Cached(Context host, Configuration config, Resources resources) {
            this.locale = LocaleKey.of(config);
            this.uiMode = config.uiMode;
            this.orientation = config.orientation;
            this.densityDpi = config.densityDpi;
            this.smallestWidthDp = config.smallestScreenWidthDp;
            this.screenWidthDp = config.screenWidthDp;
            this.resources = resources;
        }

        boolean matches(Configuration config) {
            return uiMode == config.uiMode && orientation == config.orientation
                && densityDpi == config.densityDpi && smallestWidthDp == config.smallestScreenWidthDp
                && screenWidthDp == config.screenWidthDp && locale.matches(config);
        }
    }

    private static final class LocaleKey {
        final String language, country, script, variant;

        private LocaleKey(java.util.Locale locale) {
            language = locale.getLanguage();
            country = locale.getCountry();
            script = locale.getScript();
            variant = locale.getVariant();
        }

        static LocaleKey of(Configuration config) {
            @SuppressWarnings("deprecation")
            java.util.Locale locale = config.locale;
            return new LocaleKey(locale != null ? locale : java.util.Locale.getDefault());
        }

        boolean matches(Configuration config) {
            @SuppressWarnings("deprecation")
            java.util.Locale other = config.locale;
            if (other == null) other = java.util.Locale.getDefault();
            return language.equals(other.getLanguage()) && country.equals(other.getCountry())
                && script.equals(other.getScript()) && variant.equals(other.getVariant());
        }
    }

    private HookStrings() {}

    static String get(Context host, int resource, Object... arguments) {
        try {
            return resources(host).getString(resource, arguments);
        } catch (PackageManager.NameNotFoundException error) {
            throw new IllegalStateException("HyperPods-XL resources unavailable", error);
        }
    }

    private static Resources resources(Context host) throws PackageManager.NameNotFoundException {
        Configuration config = host.getResources().getConfiguration();
        Cached cached = CACHE.get(host);
        if (cached != null && cached.matches(config)) return cached.resources;
        Configuration snapshot = new Configuration(config);
        Context module = host.createPackageContext(HubWire.APP, 0)
            .createConfigurationContext(snapshot);
        Resources resolved = module.getResources();
        CACHE.put(host, new Cached(host, snapshot, resolved));
        return resolved;
    }
}
