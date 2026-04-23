package autumn.harness.agent.utils;

import org.apache.commons.lang3.StringUtils;

import java.time.LocalDateTime;
import java.util.TimeZone;

/**
 * Timezone-aware clock for Hermes.
 * <p>
 * Provides a single ``now()`` helper that returns a timezone-aware datetime
 * based on the user's configured IANA timezone (e.g. ``Asia/Kolkata``).
 * <p>
 * Resolution order:<p>
 * 1. ``HERMES_TIMEZONE`` environment variable
 * 2. ``timezone`` key in ``~/.hermes/config.yaml``
 * 3. Falls back to the server's local time (``datetime.now().astimezone()``)
 * <p>
 * Invalid timezone values log a warning and fall back safely — Hermes never
 * crashes due to a bad timezone string.
 */
public class TimeUtils {

    private static TimeZone cachedTz;
    private static String cachedTzName;
    private static boolean cachedResolved = false;

    /**
     * Read the configured IANA timezone string (or empty string).
     * <p>
     * This does file I/O when falling through to config.yaml, so callers
     * should cache the result rather than calling on every ``now()``.
     *
     * @return
     */
    private static String resolveTimezoneName() {
        // 1. Environment variable (highest priority — set by Supervisor, etc.)
        String tzEnv = System.getProperty("HERMES_TIMEZONE", "");
        if (StringUtils.isNotBlank(tzEnv))
            return tzEnv;

        return "";
    }

    private static TimeZone getTimeZone(String name) {
        if (StringUtils.isBlank(name))
            return null;

        return TimeZone.getTimeZone(name);
    }

    public static TimeZone getTimeZone() {

        if (cachedResolved) {
            cachedTzName = resolveTimezoneName();
            cachedTz = getTimeZone(cachedTzName);
            cachedResolved = true;
        }

        return cachedTz;
    }

    public static LocalDateTime now(){

        TimeZone timeZone = getTimeZone();
        if (timeZone != null) {
            return LocalDateTime.now(timeZone.toZoneId());
        }

        return LocalDateTime.now();
    }
}
