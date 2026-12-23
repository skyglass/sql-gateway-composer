package net.skycomposer.sgc.gateway.logapply.domain;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.jmolecules.ddd.annotation.Service;

import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * Watches how long the oldest unapplied log transaction of each schema has waited, so a stuck apply is seen before its
 * clients ask: a schema whose age passes the limit is warned of once, and again only after its age came back within
 * the limit ({@code dom~unapplied-entry-age-domain-service~1}).
 */
@Service
public final class UnappliedEntryAgeDomainService {
    private final Duration limit;
    private final Set<List<String>> warned = new HashSet<>();

    /**
     * @param limit how long the oldest unapplied log transaction of a schema may wait before a warning, positive
     */
    public UnappliedEntryAgeDomainService(final Duration limit) {
        Objects.requireNonNull(limit, "limit must not be null");
        if (limit.isNegative() || limit.isZero()) {
            throw new IllegalArgumentException(ErrorMessage.error("E-SGC-179")
                    .message("The age limit {{limit}} of an unapplied transaction must be positive.", limit)
                    .mitigation("Set sgc.gateway.buffer.apply.unapplied-age-limit to a positive duration, such as 5m.")
                    .toString());
        }
        this.limit = limit;
    }

    /** @return how long the oldest unapplied log transaction of a schema may wait before a warning */
    public Duration limit() {
        return this.limit;
    }

    /**
     * @param ages the age of each schema's oldest unapplied log transaction, zero for a schema with none
     * @return the warning of each schema whose age passed the limit since the last time it was within it
     */
    // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
    public synchronized List<String> warnings(final List<UnappliedEntryAge> ages) {
        final List<String> warnings = new ArrayList<>();
        for (final UnappliedEntryAge age : ages) {
            final List<String> key = List.of(age.reference(), age.schema());
            if (age.age().compareTo(this.limit) <= 0) {
                this.warned.remove(key);
            } else if (this.warned.add(key)) {
                warnings.add(ErrorMessage.warning("W-SGC-178")
                        .message("The oldest unapplied transaction of schema {{schema}} on {{reference}} has waited "
                                + "{{age}}, longer than {{limit}}.", age.schema(), age.reference(), age.age(),
                                this.limit)
                        .mitigation("Check that {{reference}} answers and look at the apply's dead letters and the "
                                + "readiness; the apply catches up by itself once the database answers.",
                                age.reference())
                        .toString());
            }
        }
        return warnings;
    }

    /**
     * The age of a schema's oldest unapplied log transaction.
     *
     * @param reference the schema's reference
     * @param schema    the schema
     * @param age       how long its oldest unapplied log transaction has waited, zero for none
     */
    public record UnappliedEntryAge(String reference, String schema, Duration age) {
        /** Validates the age. */
        public UnappliedEntryAge {
            Objects.requireNonNull(reference, "reference must not be null");
            Objects.requireNonNull(schema, "schema must not be null");
            Objects.requireNonNull(age, "age must not be null");
        }
    }
}
