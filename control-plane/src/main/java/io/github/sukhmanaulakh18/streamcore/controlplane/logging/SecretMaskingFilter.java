package io.github.sukhmanaulakh18.streamcore.controlplane.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import java.util.regex.Pattern;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.slf4j.helpers.MessageFormatter;

/**
 * Last line of defence: no credential may reach a log line (threat T-3). The code never logs credentials; this filter
 * masks the values of known secret keys and private-key blocks if one slips through anyway. A message that needs masking
 * is denied and logged again, masked, on the same logger and level, so every appender sees only the masked text.
 */
public final class SecretMaskingFilter extends TurboFilter {

    static final String MASK = "***";

    private static final Pattern JAAS = Pattern.compile("(?i)(sasl\\.jaas\\.config\\s*[=:]\\s*).*");
    private static final Pattern QUOTED = Pattern.compile("(?i)(password\\s*=\\s*\")((?:\\\\.|[^\"\\\\])*)(\")");
    private static final Pattern KEYED = Pattern.compile(
            "(?i)((?:ssl\\.key\\.password|ssl\\.keystore\\.key|ssl\\.keystore\\.certificate\\.chain|ssl\\.truststore\\.certificates"
                    + "|clientKeyPassword|clientKeyPem|password)\\s*[=:]\\s*)(\"[^\"]*\"|\\[[^\\]]*\\]|[^\\s,;}]+)");
    // A whole personal access token; the 8-character display prefix is left readable.
    private static final Pattern ACCESS_TOKEN = Pattern.compile("sct_[A-Za-z0-9_-]{20,}");
    private static final Pattern PEM_KEY = Pattern.compile(
            "-----BEGIN ([A-Z ]*PRIVATE KEY)-----.*?-----END \\1-----", Pattern.DOTALL);

    private static final ThreadLocal<Boolean> REENTRY = ThreadLocal.withInitial(() -> false);

    /** Installs the filter on the Logback context once, and silences the Kafka loggers that dump whole configs. */
    public static void install() {
        if (!(LoggerFactory.getILoggerFactory() instanceof LoggerContext ctx)) {
            return;
        }
        boolean present = ctx.getTurboFilterList().stream().anyMatch(f -> f instanceof SecretMaskingFilter);
        if (!present) {
            SecretMaskingFilter f = new SecretMaskingFilter();
            f.setContext(ctx);
            f.start();
            ctx.addTurboFilter(f);
        }
        for (String name : new String[] {"org.apache.kafka.clients.admin.AdminClientConfig",
                "org.apache.kafka.clients.consumer.ConsumerConfig", "org.apache.kafka.common.config.AbstractConfig"}) {
            ctx.getLogger(name).setLevel(Level.WARN);
        }
    }

    /** Returns the text with secret values replaced by {@code ***}. */
    public static String mask(String text) {
        if (text == null) {
            return null;
        }
        String s = PEM_KEY.matcher(text).replaceAll("-----BEGIN $1-----" + MASK + "-----END $1-----");
        s = ACCESS_TOKEN.matcher(s).replaceAll("sct_" + MASK);
        s = JAAS.matcher(s).replaceAll("$1" + MASK);
        s = QUOTED.matcher(s).replaceAll("$1" + MASK + "$3");
        s = KEYED.matcher(s).replaceAll("$1" + MASK);
        return s;
    }

    @Override
    public FilterReply decide(Marker marker, Logger logger, Level level, String format, Object[] params, Throwable t) {
        if (format == null || REENTRY.get() || !isLevelEnabled(logger, level)) {
            return FilterReply.NEUTRAL;
        }
        String formatted = params == null || params.length == 0 ? format : MessageFormatter.arrayFormat(format, params).getMessage();
        if (formatted == null) {
            return FilterReply.NEUTRAL;
        }
        String masked = mask(formatted);
        if (masked.equals(formatted)) {
            return FilterReply.NEUTRAL;
        }
        REENTRY.set(true);
        try {
            logger.log(marker, Logger.FQCN, Level.toLocationAwareLoggerInteger(level), masked, null, t);
        } finally {
            REENTRY.set(false);
        }
        return FilterReply.DENY;
    }

    private static boolean isLevelEnabled(Logger logger, Level level) {
        return level.isGreaterOrEqual(logger.getEffectiveLevel());
    }
}
