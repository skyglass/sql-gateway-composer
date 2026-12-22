package net.skycomposer.sgc.testsupport;

import java.util.List;

import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Records what a library logs while a test provokes its failures on purpose, so that the test asserts the expected
 * lines instead of printing them into the build's output; {@link #close()} gives the log back.
 */
public final class CapturedLog implements AutoCloseable {
    private final Logger logger;
    private final ListAppender<ILoggingEvent> events = new ListAppender<>();

    private CapturedLog(final String name) {
        this.logger = (Logger) LoggerFactory.getLogger(name);
        this.events.start();
        this.logger.addAppender(this.events);
        this.logger.setAdditive(false);
    }

    /**
     * @param name the logger, such as {@code org.apache.ratis}, with every logger below it
     * @return the capture, started
     */
    public static CapturedLog of(final String name) {
        return new CapturedLog(name);
    }

    /** @return the messages logged as errors, in order */
    public List<String> errors() {
        synchronized (this.events) {
            return this.events.list.stream().filter(event -> event.getLevel().isGreaterOrEqual(Level.ERROR))
                    .map(ILoggingEvent::getFormattedMessage).toList();
        }
    }

    /** @return every message logged, in order */
    public List<String> messages() {
        synchronized (this.events) {
            return this.events.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        }
    }

    @Override
    public void close() {
        this.logger.detachAppender(this.events);
        this.logger.setAdditive(true);
        this.events.stop();
    }
}
