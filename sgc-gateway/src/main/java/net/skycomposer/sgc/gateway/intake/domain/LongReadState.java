package net.skycomposer.sgc.gateway.intake.domain;

/** The states of a {@link LongRead} ({@code dom~long-read~1}). */
public enum LongReadState {
    /** Submitted, waiting for an instance to run it. */
    SUBMITTED,
    /** Running on the database with the client's own login. */
    RUNNING,
    /** Ended with its rows in its result table. */
    COMPLETED,
    /** Ended without a result; its failure says why and what to do. */
    FAILED,
    /** Cancelled by its login. */
    CANCELLED,
    /** Its result was dropped after its time to live. */
    EXPIRED;

    /** @return whether the read never changes again */
    public boolean ended() {
        return this != SUBMITTED && this != RUNNING;
    }
}
