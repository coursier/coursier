package coursier.bootstrap.launcher;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HTTP timeouts, read from the same environment variables and Java properties as the cache module
 * (see coursier.cache.CacheEnv there), with the same defaults
 */
final class Timeouts {

    private Timeouts() {}

    static int connectTimeoutMs() {
        return timeoutMs(
            System.getenv("COURSIER_CONNECT_TIMEOUT"),
            System.getProperty("coursier.connect-timeout"),
            30 * 1000
        );
    }

    static int readTimeoutMs() {
        return timeoutMs(
            System.getenv("COURSIER_READ_TIMEOUT"),
            System.getProperty("coursier.read-timeout"),
            60 * 1000
        );
    }

    /** @return a timeout for java.net.URLConnection, 0 meaning no timeout */
    static int timeoutMs(String env, String prop, int defaultMs) {
        Integer value = parseMs(env);
        if (value == null)
            value = parseMs(prop);
        return value == null ? defaultMs : value;
    }

    private static final Pattern DURATION = Pattern.compile("([+-]?[0-9]+(?:\\.[0-9]+)?)([a-z\u00b5]+)");

    /**
     * Parses a duration written like those scala.concurrent.duration.Duration accepts, such as
     * "30 s", "1min", "500 millis", or "Inf"
     *
     * @return null if the duration is missing or can't be parsed, 0 if it means no timeout
     */
    static Integer parseMs(String value) {
        if (value == null)
            return null;
        String s = value.replaceAll("\\s", "").toLowerCase(Locale.ROOT);
        if (s.matches("0+|[+-]?inf|(plus|minus)inf|duration\\.(inf|minusinf)"))
            return 0;
        Matcher m = DURATION.matcher(s);
        if (!m.matches())
            return null;
        BigDecimal unitMs = unitMs(m.group(2));
        if (unitMs == null)
            return null;
        BigDecimal ms = new BigDecimal(m.group(1)).multiply(unitMs);
        if (ms.signum() <= 0)
            return 0;
        // rounding tiny durations to 0 would disable the timeout
        return ms.max(BigDecimal.ONE).min(BigDecimal.valueOf(Integer.MAX_VALUE)).intValue();
    }

    private static BigDecimal unitMs(String unit) {
        switch (unit) {
            case "d": case "day": case "days":
                return BigDecimal.valueOf(24L * 60L * 60L * 1000L);
            case "h": case "hr": case "hrs": case "hour": case "hours":
                return BigDecimal.valueOf(60L * 60L * 1000L);
            case "m": case "min": case "mins": case "minute": case "minutes":
                return BigDecimal.valueOf(60L * 1000L);
            case "s": case "sec": case "secs": case "second": case "seconds":
                return BigDecimal.valueOf(1000L);
            case "ms": case "milli": case "millis": case "millisecond": case "milliseconds":
                return BigDecimal.ONE;
            case "\u00b5s": case "micro": case "micros": case "microsecond": case "microseconds":
                return new BigDecimal("0.001");
            case "ns": case "nano": case "nanos": case "nanosecond": case "nanoseconds":
                return new BigDecimal("0.000001");
            default:
                return null;
        }
    }
}
