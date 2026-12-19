package net.skycomposer.sgc.gateway.intake.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Objects;
import java.util.Optional;

import org.jmolecules.ddd.annotation.ValueObject;

import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * Admits a long read ({@code dom~long-read~1}): a session that changed its role submits none, a resend under the same
 * key by the same login is the same read and another read under that key is refused, and a login runs at most
 * {@code maxRunningPerLogin} reads at once; the gateway keeps a session of the login for the read only from a token that
 * outlives the statement timeout or from a password given to it, never from a password login it only relayed.
 *
 * @param maxRunningPerLogin the most reads one login runs at once
 * @param statementTimeout   how long a read may run
 */
@ValueObject
public record LongReadAdmission(int maxRunningPerLogin, Duration statementTimeout) {
    /** PostgreSQL's {@code configuration_limit_exceeded}. */
    public static final String CONFIGURATION_LIMIT_EXCEEDED = "53400";
    /** PostgreSQL's {@code feature_not_supported}. */
    public static final String FEATURE_NOT_SUPPORTED = "0A000";
    /** PostgreSQL's {@code invalid_parameter_value}. */
    public static final String INVALID_PARAMETER_VALUE = "22023";

    /** Refuses a limit below one and a missing timeout. */
    public LongReadAdmission {
        Objects.requireNonNull(statementTimeout, "statementTimeout");
        if (maxRunningPerLogin < 1) {
            throw new IllegalArgumentException(ErrorMessage.error("E-SGC-148")
                    .message("The long reads per login {{limit}} are below 1.", maxRunningPerLogin)
                    .mitigation("Set sgc.gateway.async-queries.max-running-per-client to 1 or more.").toString());
        }
    }

    /** The login a submission comes from, as far as the gateway can keep a session of it for the read. */
    public sealed interface KeptLogin {
        /** A password login that PostgreSQL's protocol relayed: the gateway holds no password. */
        record Relayed() implements KeptLogin {
        }

        /** A password the client gave the gateway, through {@code sgc-jdbc}. */
        record Password() implements KeptLogin {
        }

        /** @param expiresAt when the client's token expires */
        record Token(Instant expiresAt) implements KeptLogin {
            /** Refuses a token without its expiry. */
            public Token {
                Objects.requireNonNull(expiresAt, "expiresAt");
            }
        }
    }

    /**
     * @param roleChanged whether the session ran {@code SET ROLE} or {@code SET SESSION AUTHORIZATION}
     * @param login       the login the gateway may keep for the read
     */
    public record SubmittingSession(boolean roleChanged, KeptLogin login) {
        /** Refuses a session without its login. */
        public SubmittingSession {
            Objects.requireNonNull(login, "login");
        }
    }

    /** What a submission gets. */
    public sealed interface Admission {
        /** @param read the new read */
        record Admitted(LongRead read) implements Admission {
        }

        /** @param read the read the same key already submitted */
        record Resent(LongRead read) implements Admission {
        }

        /** @param refusal why it is refused */
        record Refused(Refusal refusal) implements Admission {
        }
    }

    /**
     * @param submission      what the client submits
     * @param session         the session it comes from
     * @param readsOfTheLogin the reads the same login submitted that the gateway still knows
     * @return the admitted read, the read the key already submitted, or why it is refused
     */
    public Admission admit(final LongRead.Submission submission, final SubmittingSession session,
            final Collection<LongRead> readsOfTheLogin) {
        if (session.roleChanged()) {
            return new Admission.Refused(new Refusal(FEATURE_NOT_SUPPORTED, ErrorMessage.error("E-SGC-142")
                    .message("A session that changed its role cannot submit a long read.")
                    .mitigation("Run RESET ROLE or RESET SESSION AUTHORIZATION first, or log in with the role "
                            + "that should run the read; synchronous statements keep the changed role.")
                    .toString()));
        }
        final Optional<Refusal> unkept = unkept(session.login(), submission.submittedAt());
        if (unkept.isPresent()) {
            return new Admission.Refused(unkept.get());
        }
        for (final LongRead read : readsOfTheLogin) {
            if (read.submission().key().equals(submission.key())) {
                return read.submission().sql().equals(submission.sql()) ? new Admission.Resent(read)
                        : new Admission.Refused(new Refusal(INVALID_PARAMETER_VALUE, ErrorMessage.error("E-SGC-143")
                                .message("The key {{key}} already names another long read.", submission.key())
                                .mitigation("Submit a new read with a new key.").toString()));
            }
        }
        final long running = readsOfTheLogin.stream().filter(read -> !read.state().ended()).count();
        if (running >= this.maxRunningPerLogin) {
            return new Admission.Refused(new Refusal(CONFIGURATION_LIMIT_EXCEEDED, ErrorMessage.error("E-SGC-141")
                    .message("This login already runs {{running}} long reads.", running)
                    .mitigation("Wait until one ends, cancel one, or raise "
                            + "sgc.gateway.async-queries.max-running-per-client.")
                    .toString()));
        }
        return new Admission.Admitted(LongRead.submitted(submission));
    }

    private Optional<Refusal> unkept(final KeptLogin login, final Instant submittedAt) {
        return switch (login) {
            case KeptLogin.Password _ -> Optional.empty();
            case KeptLogin.Relayed _ -> Optional.of(new Refusal(FEATURE_NOT_SUPPORTED,
                    ErrorMessage.error("E-SGC-149")
                            .message("A password login that the gateway only relayed cannot submit a long read: the "
                                    + "gateway holds no password to keep a session for it.")
                            .mitigation("Log in with a token as the password, or connect through sgc-jdbc.").toString()));
            case KeptLogin.Token(final Instant expiresAt) -> expiresAt.isBefore(submittedAt.plus(this.statementTimeout))
                    ? Optional.of(new Refusal(FEATURE_NOT_SUPPORTED, ErrorMessage.error("E-SGC-150")
                            .message("The login's token expires at {{expiry}}, before a long read submitted now could "
                                    + "end.", expiresAt)
                            .mitigation("Log in with a fresh token that outlives "
                                    + "sgc.gateway.async-queries.statement-timeout, or lower that timeout.")
                            .toString()))
                    : Optional.empty();
        };
    }
}
