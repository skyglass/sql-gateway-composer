package net.skycomposer.sgc.gateway.intake.internal.adapter.micrometer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

// [utest -> dsn~provider-rewrites-writes-into-typed-slots~1]
class MicrometerPinRefusalsTest {

    @Test
    void countsARefusalByItsRuleAndLogsItWithTheGatewaysVersion() {
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final List<String> logged = new ArrayList<>();
        final Logger log = Logger.getLogger(MicrometerPinRefusals.class.getName());
        final Handler capture = new Handler() {
            @Override
            public void publish(final LogRecord entry) {
                logged.add(new SimpleFormatter().formatMessage(entry));
            }

            @Override
            public void flush() {
                // nothing buffered
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
        log.addHandler(capture);
        log.setUseParentHandlers(false);
        try {
            new MicrometerPinRefusals(registry, "0.1.2").refused("E-PG-18", "rewind-bank");
            new MicrometerPinRefusals(registry).refused("E-PG-18", "rewind-bank");
        } finally {
            log.removeHandler(capture);
            log.setUseParentHandlers(true);
        }
        assertThat(logged).containsExactly(
                "A write into an exclusive replicable virtual schema on reference rewind-bank was refused by the rule "
                        + "E-PG-18 of gateway version 0.1.2.",
                "A write into an exclusive replicable virtual schema on reference rewind-bank was refused by the rule "
                        + "E-PG-18 of gateway version development.");
        assertThat(registry.get(MicrometerPinRefusals.NAME).tags("check", "E-PG-18").counter().count()).isEqualTo(2.0);
    }
}
