package net.skycomposer.sgc.database.spi;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * The outcome of a forwarded login.
 *
 * @param accepted   whether the database accepted the login
 * @param sessionEnd completes with an error message when the gateway ends the session; it never completes for a login
 *                   whose session the gateway does not end, such as a password login
 * @param kind       how the client logged in
 * @param kept       the login the gateway holds and can open another session with, such as the client's token; empty
 *                   for a password login it only relayed
 */
public record ForwardedLogin(boolean accepted, CompletableFuture<String> sessionEnd, LoginKind kind,
        Optional<LoginCredentials> kept) {
    /**
     * @param accepted   whether the database accepted the login
     * @param sessionEnd completes when the gateway ends the session
     * @param kind       how the client logged in
     */
    public ForwardedLogin(final boolean accepted, final CompletableFuture<String> sessionEnd, final LoginKind kind) {
        this(accepted, sessionEnd, kind, Optional.empty());
    }

    /**
     * @param accepted   whether the database accepted the password login
     * @param sessionEnd completes when the gateway ends the session
     */
    public ForwardedLogin(final boolean accepted, final CompletableFuture<String> sessionEnd) {
        this(accepted, sessionEnd, LoginKind.PASSWORD);
    }

    /** @return a refused password login */
    public static ForwardedLogin refused() {
        return refused(LoginKind.PASSWORD);
    }

    /**
     * @param kind how the client logged in
     * @return a refused login
     */
    public static ForwardedLogin refused(final LoginKind kind) {
        return new ForwardedLogin(false, new CompletableFuture<>(), kind);
    }

    /** @return an accepted login whose session the gateway does not end */
    public static ForwardedLogin admitted() {
        return new ForwardedLogin(true, new CompletableFuture<>());
    }
}
