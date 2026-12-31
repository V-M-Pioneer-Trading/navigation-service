package de.vnm.navigation.config;

import ch.qos.logback.classic.pattern.MessageConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.StackTraceElementProxy;
import org.springframework.boot.logging.logback.ExtendedWhitespaceThrowableProxyConverter;

import java.util.Arrays;
import java.util.regex.Pattern;

/**
 * The two converters {@code logback-spring.xml} puts in place of {@code %m} and {@code %wEx}: every
 * control character and line separator of a message, and of an exception's text (causes and
 * suppressed ones included), is printed as a space. Stack frames keep their own lines.
 */
public final class OneLine {

    private static final Pattern BREAKS = Pattern.compile("[\\p{Cc}\\u2028\\u2029]");

    private OneLine() {}

    private static String of(String text) {
        return text == null ? null : BREAKS.matcher(text).replaceAll(" ");
    }

    public static class Message extends MessageConverter {
        @Override
        public String convert(ILoggingEvent event) {
            return of(super.convert(event));
        }
    }

    public static class Trace extends ExtendedWhitespaceThrowableProxyConverter {
        @Override
        protected String throwableProxyToString(IThrowableProxy throwable) {
            return super.throwableProxyToString(new Cleaned(throwable));
        }
    }

    /** The same throwable, its texts on one line. */
    private record Cleaned(IThrowableProxy original) implements IThrowableProxy {

        private static IThrowableProxy of(IThrowableProxy throwable) {
            return throwable == null ? null : new Cleaned(throwable);
        }

        @Override
        public String getMessage() {
            return OneLine.of(original.getMessage());
        }

        @Override
        public String getClassName() {
            return original.getClassName();
        }

        @Override
        public StackTraceElementProxy[] getStackTraceElementProxyArray() {
            return original.getStackTraceElementProxyArray();
        }

        @Override
        public int getCommonFrames() {
            return original.getCommonFrames();
        }

        @Override
        public IThrowableProxy getCause() {
            return of(original.getCause());
        }

        @Override
        public IThrowableProxy[] getSuppressed() {
            return Arrays.stream(original.getSuppressed()).map(Cleaned::of).toArray(IThrowableProxy[]::new);
        }

        @Override
        public boolean isCyclic() {
            return original.isCyclic();
        }
    }
}
