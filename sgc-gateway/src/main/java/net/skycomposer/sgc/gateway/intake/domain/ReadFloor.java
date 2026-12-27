package net.skycomposer.sgc.gateway.intake.domain;

import java.util.OptionalLong;

import org.jmolecules.ddd.annotation.ValueObject;

/**
 * The read floor of one session of the gateway's protocol ({@code dom~read-floor~1}): the lowest position its next
 * read of an exclusive replicable virtual schema may come from. A write's position and each read's boundary raise it,
 * and nothing lowers it, so the session reads its own writes and never sees time go backwards.
 *
 * @param position the lowest position the session's next read may come from
 */
@ValueObject
public record ReadFloor(long position) {
    private static final ReadFloor NONE = new ReadFloor(0);

    /** @return the floor of a new session, which reads from any position */
    public static ReadFloor none() {
        return NONE;
    }

    /**
     * @param reached a write's position or a read's boundary
     * @return the floor raised to it, or this floor when it is already higher
     */
    public ReadFloor raisedTo(final long reached) {
        return reached > this.position ? new ReadFloor(reached) : this;
    }

    /**
     * A database admits a read when it applied at least the floor and its lag is within the accepted lag.
     *
     * @param applied     the database's applied position
     * @param head        the log head
     * @param acceptedLag the most lag, in transactions, the session accepts; empty for any lag
     * @return whether the database admits the session's read
     */
    public boolean admits(final long applied, final long head, final OptionalLong acceptedLag) {
        return applied >= this.position && (acceptedLag.isEmpty() || head - applied <= acceptedLag.getAsLong());
    }
}
