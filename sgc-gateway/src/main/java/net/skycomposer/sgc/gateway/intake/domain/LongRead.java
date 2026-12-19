package net.skycomposer.sgc.gateway.intake.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

import org.jmolecules.ddd.annotation.ValueObject;

import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * A read a client submitted to run later and fetches by its query ID ({@code dom~long-read~1}, ADR-144): it moves from
 * {@code SUBMITTED} to {@code RUNNING} to {@code COMPLETED}, {@code FAILED}, or {@code CANCELLED}, a completed read
 * expires after its time to live, and a read in an end state never changes again; only its login sees it.
 *
 * @param submission what the client submitted
 * @param progress   how far it is
 */
@ValueObject
public record LongRead(Submission submission, Progress progress) {
    /** PostgreSQL's {@code insufficient_privilege}. */
    public static final String INSUFFICIENT_PRIVILEGE = "42501";
    /** PostgreSQL's {@code program_limit_exceeded}. */
    public static final String PROGRAM_LIMIT_EXCEEDED = "54000";
    /** PostgreSQL's {@code query_canceled}, which a statement timeout answers. */
    public static final String QUERY_CANCELED = "57014";
    /** PostgreSQL's {@code connection_failure}. */
    public static final String CONNECTION_FAILURE = "08006";

    /**
     * @param queryId     the query ID
     * @param key         the idempotency key
     * @param login       the submitting login
     * @param sql         the read
     * @param submittedAt when it was submitted
     */
    public record Submission(String queryId, String key, String login, String sql, Instant submittedAt) {
        /** Refuses a submission without one of its parts. */
        public Submission {
            Objects.requireNonNull(queryId, "queryId");
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(login, "login");
            Objects.requireNonNull(sql, "sql");
            Objects.requireNonNull(submittedAt, "submittedAt");
        }
    }

    /**
     * @param state       the state
     * @param startedAt   when it started, or null
     * @param endedAt     when it ended, or null
     * @param rowCount    its rows once completed
     * @param leaseHolder the instance that runs it, or null
     * @param failure     why it failed, or null
     */
    public record Progress(LongReadState state, Instant startedAt, Instant endedAt, long rowCount, String leaseHolder,
            Refusal failure) {
        /** Refuses a progress without its state. */
        public Progress {
            Objects.requireNonNull(state, "state");
        }
    }

    /** Refuses a read without its submission or progress. */
    public LongRead {
        Objects.requireNonNull(submission, "submission");
        Objects.requireNonNull(progress, "progress");
    }

    /**
     * @param submission what the client submitted
     * @return the read, submitted
     */
    public static LongRead submitted(final Submission submission) {
        return new LongRead(submission, new Progress(LongReadState.SUBMITTED, null, null, 0, null, null));
    }

    /** @return its state */
    public LongReadState state() {
        return this.progress.state();
    }

    /**
     * @param instance the instance that runs it under its lease
     * @param at       when it started
     * @return the read, running; unchanged unless it was submitted
     */
    public LongRead started(final String instance, final Instant at) {
        if (state() != LongReadState.SUBMITTED) {
            return this;
        }
        return with(new Progress(LongReadState.RUNNING, at, null, 0, instance, null));
    }

    /**
     * @param rows its rows
     * @param at   when it ended
     * @return the read, completed; unchanged unless it was running
     */
    public LongRead completed(final long rows, final Instant at) {
        if (state() != LongReadState.RUNNING) {
            return this;
        }
        return with(new Progress(LongReadState.COMPLETED, this.progress.startedAt(), at, rows,
                this.progress.leaseHolder(), null));
    }

    /**
     * @param at when its login cancelled it
     * @return the read, cancelled; unchanged once it ended
     */
    public LongRead cancelled(final Instant at) {
        if (state().ended()) {
            return this;
        }
        return with(new Progress(LongReadState.CANCELLED, this.progress.startedAt(), at, 0,
                this.progress.leaseHolder(), null));
    }

    /**
     * @param instance the instance whose lease ended
     * @param at       when the lease ended
     * @return the read, failed when that instance took or ran it; unchanged otherwise
     */
    public LongRead leaseEnded(final String instance, final Instant at) {
        if (state().ended() || !instance.equals(this.progress.leaseHolder())) {
            return this;
        }
        return failed(new Refusal(CONNECTION_FAILURE, ErrorMessage.error("E-SGC-144")
                .message("The long read {{query}} stopped, because the gateway instance {{instance}} that ran it "
                        + "stopped.", this.submission.queryId(), instance)
                .mitigation("Submit the read again with a new key.").toString()), at);
    }

    /**
     * @param bytes    the size its result reached
     * @param maxBytes the most a result may hold
     * @param at       when it was measured
     * @return the read, failed when the result is larger than allowed; unchanged otherwise
     */
    public LongRead resultGrew(final long bytes, final long maxBytes, final Instant at) {
        if (state() != LongReadState.RUNNING || bytes <= maxBytes) {
            return this;
        }
        return failed(new Refusal(PROGRAM_LIMIT_EXCEEDED, ErrorMessage.error("E-SGC-145")
                .message("The result of the long read {{query}} is larger than {{max}} bytes.",
                        this.submission.queryId(), maxBytes)
                .mitigation("Read fewer rows or columns, or raise sgc.gateway.async-queries.max-result-size.")
                .toString()), at);
    }

    /**
     * @param timeout how long a read may run
     * @param now     the time now
     * @return the read, failed when it ran longer; unchanged otherwise
     */
    public LongRead timedOut(final Duration timeout, final Instant now) {
        if (state() != LongReadState.RUNNING || now.isBefore(this.progress.startedAt().plus(timeout))) {
            return this;
        }
        return failed(new Refusal(QUERY_CANCELED, ErrorMessage.error("E-SGC-146")
                .message("The long read {{query}} ran longer than {{timeout}}.", this.submission.queryId(), timeout)
                .mitigation("Make the read faster, or raise sgc.gateway.async-queries.statement-timeout.")
                .toString()), now);
    }

    /**
     * @param now        the time now
     * @param timeToLive how long a result lives after its read completed
     * @return the read, expired when its result outlived its time to live; unchanged otherwise
     */
    public LongRead expired(final Instant now, final Duration timeToLive) {
        if (state() != LongReadState.COMPLETED || now.isBefore(this.progress.endedAt().plus(timeToLive))) {
            return this;
        }
        return with(new Progress(LongReadState.EXPIRED, this.progress.startedAt(), this.progress.endedAt(),
                this.progress.rowCount(), this.progress.leaseHolder(), null));
    }

    /**
     * @param login the login that asks for the read
     * @return why it may not see the read, naming nothing of it; empty for the submitting login
     */
    public Optional<Refusal> refusalFor(final String login) {
        if (this.submission.login().equals(login)) {
            return Optional.empty();
        }
        return Optional.of(invisible());
    }

    /** @return the refusal of a read a login may not see or the gateway does not know, which tells neither apart */
    public static Refusal invisible() {
        return new Refusal(INSUFFICIENT_PRIVILEGE, ErrorMessage.error("E-SGC-147")
                .message("This login may not see the long read it asked for.")
                .mitigation("Ask with the login that submitted the read.").toString());
    }

    /**
     * @param refusal the database's refusal of the read, with its SQLSTATE
     * @param at      when it refused
     * @return the read, failed with the database's refusal; unchanged once it ended
     */
    public LongRead failedBy(final Refusal refusal, final Instant at) {
        if (state().ended()) {
            return this;
        }
        return failed(refusal, at);
    }

    private LongRead failed(final Refusal failure, final Instant at) {
        return with(new Progress(LongReadState.FAILED, this.progress.startedAt(), at, 0, this.progress.leaseHolder(),
                failure));
    }

    private LongRead with(final Progress next) {
        return new LongRead(this.submission, next);
    }
}
