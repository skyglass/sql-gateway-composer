package net.skycomposer.sgc.gateway.logapply.domain;

import java.util.ArrayList;
import java.util.List;

import org.jmolecules.ddd.annotation.ValueObject;

import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites.Logged;

/**
 * The log transactions that one database commit applies (ADR-210): the longest run from the start of the unapplied
 * log that stays within the batch limits, and at least one transaction, so a transaction larger than a limit is still
 * applied, alone.
 *
 * @param members the log transactions, in log order
 */
@ValueObject
public record BufferedApplyBatch(List<Logged> members) {

    /** Copies the members. */
    public BufferedApplyBatch {
        members = List.copyOf(members);
    }

    /**
     * @param unapplied the unapplied log transactions, in log order, at least one
     * @param limits    the batch limits
     * @return the batch
     */
    public static BufferedApplyBatch of(final List<Logged> unapplied, final Limits limits) {
        final List<Logged> members = new ArrayList<>();
        long statements = 0;
        long bytes = 0;
        for (final Logged logged : unapplied) {
            statements += logged.writes().size();
            bytes += logged.sizeInBytes();
            if (!members.isEmpty() && (members.size() == limits.maxTransactions()
                    || statements > limits.maxStatements() || bytes > limits.maxBytes())) {
                break;
            }
            members.add(logged);
        }
        return new BufferedApplyBatch(members);
    }

    /**
     * The batch limits; they bound a batch and refuse nothing.
     *
     * @param maxTransactions the most log transactions of one batch
     * @param maxStatements   the most statements of one batch
     * @param maxBytes        the most bytes of statements and parameters of one batch
     * @param maxChangedRows  the most rows one log transaction may change; one that changes more is a dead letter
     */
    public record Limits(int maxTransactions, int maxStatements, long maxBytes, long maxChangedRows) {
        /** The default of {@code sgc.gateway.buffer.apply.max-changed-rows}. */
        public static final long DEFAULT_MAX_CHANGED_ROWS = 1_000_000_000;

        /**
         * The limits with the default limit of changed rows.
         *
         * @param maxTransactions the most log transactions of one batch
         * @param maxStatements   the most statements of one batch
         * @param maxBytes        the most bytes of statements and parameters of one batch
         */
        public Limits(final int maxTransactions, final int maxStatements, final long maxBytes) {
            this(maxTransactions, maxStatements, maxBytes, DEFAULT_MAX_CHANGED_ROWS);
        }

        /** Validates the limits. */
        public Limits {
            if (maxTransactions < 1 || maxStatements < 1 || maxBytes < 1 || maxChangedRows < 1) {
                throw new IllegalArgumentException(ErrorMessage.error("E-SGC-113")
                        .message("The apply's limits {{transactions}} transactions, {{statements}} statements, "
                                + "{{bytes}} bytes, and {{rows}} changed rows must be positive.", maxTransactions,
                                maxStatements, maxBytes, maxChangedRows)
                        .mitigation("Set sgc.gateway.buffer.apply.max-transactions, max-statements, max-bytes, and "
                                + "max-changed-rows to more than zero.")
                        .toString());
            }
        }
    }
}
