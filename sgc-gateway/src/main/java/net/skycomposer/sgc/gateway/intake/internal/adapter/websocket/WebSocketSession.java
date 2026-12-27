package net.skycomposer.sgc.gateway.intake.internal.adapter.websocket;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.StatusCode;
import org.eclipse.jetty.websocket.api.exceptions.MessageTooLargeException;

import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.SerialExecutor;
import net.skycomposer.sgc.gateway.intake.application.service.NeutralLogin;
import net.skycomposer.sgc.gateway.intake.application.service.NeutralProtocolSessionServerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.NeutralResult;
import net.skycomposer.sgc.gateway.intake.application.service.NeutralSession;
import net.skycomposer.sgc.gateway.intake.application.service.ProtocolSessionKeeperUseCase;
import net.skycomposer.sgc.gateway.intake.domain.Refusal;
import net.skycomposer.sgc.gateway.intake.internal.adapter.websocket.NeutralMessages.Command;
import net.skycomposer.sgc.gateway.intake.internal.adapter.websocket.NeutralMessages.MalformedMessage;
import tools.jackson.databind.JsonNode;

/**
 * One connection of the gateway's WebSocket protocol (ADR-152): its first message must be the login; each later
 * command runs on the session's own virtual thread, in order, so a slow client or a long statement slows only its own
 * session, while a {@code cancel} reaches the database at once. A drain or an expired token ends the session with a
 * message that carries the error code, and a dropped connection closes the provider's session and gives the lease
 * back.
 */
public final class WebSocketSession implements Session.Listener {
    /** The most messages of a session that may wait for their answers before the session stops reading more. */
    static final int WAITING_COMMANDS = 1024;
    /** The longest close reason WebSocket allows, in bytes. */
    static final int LONGEST_CLOSE_REASON = 123;

    private final NeutralProtocolSessionServerUseCase server;
    private final ProtocolSessionKeeperUseCase keeper;
    private final long maxMessageSize;
    private final long maxWaitingSize;
    private final java.util.concurrent.atomic.AtomicLong waitingBytes = new java.util.concurrent.atomic.AtomicLong();
    private final Object demandLock = new Object();
    private boolean paused;
    private final AtomicReference<Thread> commandThread = new AtomicReference<>();
    private final StringBuilder partial = new StringBuilder();
    private long messageBytes;
    private boolean tooLarge;
    private final SerialExecutor commands;
    private final AtomicReference<NeutralSession> loggedIn = new AtomicReference<>();
    private volatile boolean loginSent;
    private final AtomicReference<Session> connection = new AtomicReference<>();
    private final WebSocketConnector.Settings settings;
    private volatile java.time.Instant lastAnswered = java.time.Instant.now();
    private volatile boolean closed;
    /** The commands other than fetches run so far: a read ahead queued before one of them is dropped. */
    private final java.util.concurrent.atomic.AtomicLong commandsRun = new java.util.concurrent.atomic.AtomicLong();
    /**
     * The chunks read ahead, oldest first, at most {@link #CHUNKS_AHEAD}: added on the session's queue, and taken there
     * or by a fetch answered at once.
     */
    private final java.util.Deque<Prefetched> prefetched = new java.util.concurrent.ConcurrentLinkedDeque<>();
    private final Executor encoder;
    private volatile boolean readQueued;
    private static final int CHUNKS_AHEAD = 2;
    private static final String RESULT_SET_HANDLE = "resultSetHandle";
    /** The client's commands queued or running; a ready chunk is answered at once only while there is none. */
    private final java.util.concurrent.atomic.AtomicInteger waitingCommands =
            new java.util.concurrent.atomic.AtomicInteger();
    private final Object readAhead = new Object();

    /**
     * The answer to the next fetch of a result, read and encoded while the client still handled the previous chunk.
     *
     * @param handle the result's handle
     * @param answer the next fetch's answer
     * @param rows   the rows the next fetch asked for
     * @param more   whether the result has more rows after it
     */
    private record Prefetched(int handle, java.util.concurrent.CompletableFuture<String> answer, int rows,
            boolean more) {
    }

    /**
     * @param server         logs the client in and admits its first message
     * @param keeper         leases the session and counts its login
     * @param settings       the largest message and the most waiting bytes the installation allows
     * @param threads        the connector's threads, which run the session's commands in order
     */
    WebSocketSession(final NeutralProtocolSessionServerUseCase server, final ProtocolSessionKeeperUseCase keeper,
            final WebSocketConnector.Settings settings, final Executor threads) {
        this.commands = new SerialExecutor("the commands of a WebSocket session", threads, WAITING_COMMANDS);
        this.encoder = threads;
        this.server = server;
        this.keeper = keeper;
        this.maxMessageSize = settings.maxMessageSize();
        this.maxWaitingSize = settings.maxWaitingSize();
        this.settings = settings;
    }

    @Override
    public void onWebSocketOpen(final Session session) {
        this.connection.set(session);
        session.demand();
    }

    /**
     * Collects a message's fragments and ends the session as soon as the message passes the installation's limit,
     * without keeping more of it.
     */
    @Override
    public void onWebSocketPartialText(final String fragment, final boolean last) {
        if (this.tooLarge) {
            return;
        }
        this.messageBytes += fragment.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (this.messageBytes > this.maxMessageSize) {
            this.tooLarge = true;
            this.partial.setLength(0);
            endForTheSize();
            return;
        }
        this.partial.append(fragment);
        if (!last) {
            demand();
            return;
        }
        final String text = this.partial.toString();
        final long bytes = this.messageBytes;
        this.partial.setLength(0);
        this.messageBytes = 0;
        handle(text, bytes);
        demandWhileThereIsRoom();
    }

    /**
     * Reads the client's next message while fewer than {@link #WAITING_COMMANDS} messages and the installation's
     * waiting bytes wait for their answers; otherwise stops reading, so that TCP slows the client down, until the
     * answers went out.
     */
    // [impl -> dsn~websocket-sessions-slow-a-fast-client-down~1]
    private void demandWhileThereIsRoom() {
        synchronized (this.demandLock) {
            if (this.commands.waiting() < WAITING_COMMANDS && this.waitingBytes.get() < this.maxWaitingSize) {
                this.paused = false;
                demand();
            } else {
                this.paused = true;
            }
        }
    }

    private void answered(final long bytes) {
        this.waitingBytes.addAndGet(-bytes);
        synchronized (this.demandLock) {
            if (!this.paused) {
                return;
            }
        }
        demandWhileThereIsRoom();
    }

    private void demand() {
        final Session session = this.connection.get();
        if (session != null && session.isOpen()) {
            session.demand();
        }
    }

    private void handle(final String text, final long bytes) {
        final JsonNode message;
        final Command command;
        try {
            message = NeutralMessages.request(text);
            command = NeutralMessages.command(message);
        } catch (final MalformedMessage malformed) {
            send(NeutralMessages.malformed(malformed));
            return;
        }
        if (!this.loginSent) {
            final Optional<Refusal> refusal = this.server.firstMessage(command.messageName());
            if (refusal.isPresent()) {
                end(refusal.get().sqlState(), refusal.get().message(), StatusCode.POLICY_VIOLATION);
                return;
            }
            this.loginSent = true;
        }
        if (command == Command.CANCEL) {
            final NeutralSession session = this.loggedIn.get();
            if (session != null) {
                session.cancel();
            }
        }
        if (command == Command.FETCH && answeredAtOnce(message)) {
            return;
        }
        this.waitingBytes.addAndGet(bytes);
        this.waitingCommands.incrementAndGet();
        if (!this.commands.offer(() -> {
            try {
                run(command, message);
            } finally {
                this.lastAnswered = java.time.Instant.now();
                this.waitingCommands.decrementAndGet();
                answered(bytes);
            }
        })) {
            this.waitingCommands.decrementAndGet();
            this.waitingBytes.addAndGet(-bytes);
        }
    }

    @Override
    public void onWebSocketError(final Throwable cause) {
        if (cause instanceof MessageTooLargeException) {
            endForTheSize();
        }
    }

    private void endForTheSize() {
        end("54000", ErrorMessage.error("E-SGC-53")
                .message("The client sent a message above the {{limit}} bytes the installation allows.",
                        this.maxMessageSize)
                .mitigation("Send smaller messages, such as a batch split into parts, or ask the operator to raise "
                        + "sgc.gateway.ws.max-message-size.")
                .toString(), StatusCode.MESSAGE_TOO_LARGE);
    }

    @Override
    public void onWebSocketClose(final int statusCode, final String reason, final Callback callback) {
        closeSession();
        callback.succeed();
    }

    private void run(final Command command, final JsonNode message) {
        this.commandThread.set(Thread.currentThread());
        try {
            if (command == Command.LOGIN) {
                logIn(message);
                return;
            }
            final NeutralSession session = this.loggedIn.get();
            if (session == null) {
                return;
            }
            if (command != Command.FETCH) {
                this.commandsRun.incrementAndGet();
            }
            if (command == Command.DISCONNECT) {
                closeSession();
                this.connection.get().close(StatusCode.NORMAL, "disconnect", Callback.NOOP);
                return;
            }
            send(NeutralMessages.warned(answer(session, command, message), session.warnings()));
        } catch (final MalformedMessage malformed) {
            send(NeutralMessages.malformed(malformed));
        } catch (final ProviderException refused) {
            send(NeutralMessages.error(refused.sqlState(), refused.getMessage()));
        }
    }

    private void logIn(final JsonNode message) throws MalformedMessage {
        if (this.loggedIn.get() != null) {
            throw new MalformedMessage("is a second login of the session");
        }
        final NeutralLogin login = NeutralMessages.login(message);
        final var outcome = this.server.logIn(login,
                this.keeper.lease(NeutralProtocolSessionServerUseCase.PROTOCOL));
        switch (outcome) {
            case NeutralProtocolSessionServerUseCase.LoginOutcome.LoggedIn(NeutralSession session,
                    String provider) -> {
                this.keeper.loginEnded(NeutralProtocolSessionServerUseCase.PROTOCOL, login.credentials().kind(),
                        true);
                this.loggedIn.set(session);
                session.end().thenAccept(ended -> endAfterTheAnswer(ended.sqlState(), ended.message()));
                send(NeutralMessages.ok(NeutralMessages.loggedIn(login.protocolVersion(), provider,
                        UUID.randomUUID().toString())));
                if (!this.connection.get().isOpen()) {
                    closeSession();
                }
            }
            case NeutralProtocolSessionServerUseCase.LoginOutcome.Refused(Refusal refusal) -> {
                this.keeper.loginEnded(NeutralProtocolSessionServerUseCase.PROTOCOL, login.credentials().kind(),
                        false);
                end(refusal.sqlState(), refusal.message(), StatusCode.POLICY_VIOLATION);
            }
        }
    }

    /**
     * Answers a fetch with the chunk read ahead for its result, or reads it now, and then reads the next chunk ahead,
     * so that the database, the gateway, and the client work at the same time instead of in turn.
     */
    private String fetch(final NeutralSession session, final int handle, final int rows) throws ProviderException {
        final Prefetched ready = oldest(handle);
        if (ready != null) {
            this.prefetched.remove(ready);
            if (ready.more()) {
                prefetch(session, handle, ready.rows());
            }
            return ready.answer().join();
        }
        final NeutralResult.ResultSet chunk = session.fetch(handle, rows);
        if (chunk.more()) {
            prefetch(session, handle, rows);
        }
        return NeutralMessages.okChunk(chunk);
    }

    /**
     * Answers a fetch on arrival with its chunk read ahead and encoded, while the session's queue reads the next one,
     * so that reads and answers overlap instead of taking turns; only while no command waits, so that the answers
     * keep the commands' order, and not after an idle pause, so that an idle cursor's release comes first.
     *
     * @return whether the fetch was answered
     */
    // [impl -> dsn~result-chunks-travel-ahead-of-fetches~1]
    private boolean answeredAtOnce(final JsonNode message) {
        final NeutralSession session = this.loggedIn.get();
        if (session == null || this.waitingCommands.get() > 0 || idleAt(java.time.Instant.now())) {
            return false;
        }
        final int handle;
        try {
            handle = NeutralMessages.number(message, RESULT_SET_HANDLE);
            NeutralMessages.number(message, "numRows");
        } catch (final MalformedMessage _) {
            return false;
        }
        final Prefetched ready = oldest(handle);
        if (ready == null || !ready.answer().isDone()) {
            return false;
        }
        this.prefetched.remove(ready);
        if (ready.more()) {
            prefetch(session, handle, ready.rows());
        }
        send(ready.answer().join());
        this.lastAnswered = java.time.Instant.now();
        return true;
    }

    /**
     * Reads a result's next chunk on the session's queue, after the answer that is about to go out, unless the client
     * sent a command other than a fetch first; a database refusal becomes that fetch's answer, as it would have been.
     */
    // [impl -> dsn~result-chunks-travel-ahead-of-fetches~1]
    private void prefetch(final NeutralSession session, final int handle, final int rows) {
        synchronized (this.readAhead) {
            final Prefetched newest = newest(handle);
            if (this.readQueued || this.prefetched.size() >= CHUNKS_AHEAD || newest != null && !newest.more()) {
                return;
            }
            final long after = this.commandsRun.get();
            this.readQueued = true;
            final boolean queued = this.commands.offer(() -> {
                this.readQueued = false;
                if (this.commandsRun.get() != after || this.loggedIn.get() != session) {
                    return;
                }
                try {
                    final NeutralResult.ResultSet chunk = session.fetch(handle, rows);
                    this.prefetched.addLast(new Prefetched(handle, encoded(chunk), rows, chunk.more()));
                    if (chunk.more()) {
                        prefetch(session, handle, rows);
                    }
                } catch (final ProviderException refused) {
                    this.prefetched.addLast(new Prefetched(handle,
                            java.util.concurrent.CompletableFuture.completedFuture(
                                    NeutralMessages.error(refused.sqlState(), refused.getMessage())), rows, false));
                }
            });
            if (!queued) {
                this.readQueued = false;
            }
        }
    }

    /**
     * Encodes a chunk on the connector's threads while the session's queue reads the next; a chunk with arrays is
     * encoded here, because an array may read from the database connection that the queue is using.
     */
    private java.util.concurrent.CompletableFuture<String> encoded(final NeutralResult.ResultSet chunk) {
        if (chunk.columns().stream().noneMatch(column -> "ARRAY".equals(column.type()))) {
            try {
                return java.util.concurrent.CompletableFuture.supplyAsync(() -> NeutralMessages.okChunk(chunk),
                        this.encoder);
            } catch (final java.util.concurrent.RejectedExecutionException _) {
                // encoded here below
            }
        }
        return java.util.concurrent.CompletableFuture.completedFuture(NeutralMessages.okChunk(chunk));
    }

    private Prefetched oldest(final int handle) {
        for (final Prefetched ready : this.prefetched) {
            if (ready.handle() == handle) {
                return ready;
            }
        }
        return null;
    }

    private Prefetched newest(final int handle) {
        final java.util.Iterator<Prefetched> newestFirst = this.prefetched.descendingIterator();
        while (newestFirst.hasNext()) {
            final Prefetched ready = newestFirst.next();
            if (ready.handle() == handle) {
                return ready;
            }
        }
        return null;
    }

    private String answer(final NeutralSession session, final Command command, final JsonNode message)
            throws MalformedMessage, ProviderException {
        return switch (command) {
            case EXECUTE -> NeutralMessages.okResult(session.execute(
                    NeutralMessages.required(message, "sqlText"), NeutralMessages.fetchSize(message)));
            case EXECUTE_BATCH -> NeutralMessages.ok(NeutralMessages.result(session.executeBatch(
                    NeutralMessages.sqlTexts(message))));
            case CREATE_PREPARED_STATEMENT -> NeutralMessages.ok(NeutralMessages.prepared(session.prepare(
                    NeutralMessages.required(message, "sqlText"))));
            case EXECUTE_PREPARED_STATEMENT -> NeutralMessages.okResult(session.executePrepared(
                    NeutralMessages.number(message, "statementHandle"), NeutralMessages.parameters(message),
                    NeutralMessages.fetchSize(message)));
            case CLOSE_PREPARED_STATEMENT -> {
                session.closePrepared(NeutralMessages.number(message, "statementHandle"));
                yield NeutralMessages.ok(null);
            }
            case FETCH -> fetch(session, NeutralMessages.number(message, RESULT_SET_HANDLE),
                    NeutralMessages.number(message, "numRows"));
            case CLOSE_RESULT_SET -> {
                final int handle = NeutralMessages.number(message, RESULT_SET_HANDLE);
                this.prefetched.removeIf(ready -> ready.handle() == handle);
                session.closeResult(handle);
                yield NeutralMessages.ok(null);
            }
            case GET_ATTRIBUTES -> NeutralMessages.ok(NeutralMessages.attributes(session.attributes()));
            case SET_ATTRIBUTES -> {
                session.setAttributes(NeutralMessages.autocommit(message), NeutralMessages.currentSchema(message),
                        NeutralMessages.readOnly(message));
                NeutralMessages.maxReadLagTransactions(message).ifPresent(session::acceptReadLag);
                yield NeutralMessages.ok(NeutralMessages.attributes(session.attributes()));
            }
            case COMMIT -> {
                session.commit();
                yield NeutralMessages.ok(null);
            }
            case ROLLBACK -> {
                session.rollback();
                yield NeutralMessages.ok(null);
            }
            case GET_METADATA -> NeutralMessages.ok(NeutralMessages.chunk(session.metadata(
                    NeutralMessages.metadata(message), NeutralMessages.fetchSize(message))));
            case CANCEL -> NeutralMessages.ok(null);
            case LOGIN, DISCONNECT -> throw new MalformedMessage("is out of the session's order");
        };
    }

    /**
     * Ends the session for the instance: at once when no command runs, or after the answer of the command that ended
     * it, such as the commit that ended the last transaction of a draining instance.
     */
    private void endAfterTheAnswer(final String sqlState, final String message) {
        if (Thread.currentThread() != this.commandThread.get()) {
            end(sqlState, message, StatusCode.SHUTDOWN);
            return;
        }
        if (!this.commands.offer(() -> end(sqlState, message, StatusCode.SHUTDOWN))) {
            end(sqlState, message, StatusCode.SHUTDOWN);
        }
    }

    /**
     * Sends the message and closes the connection with a status and the message's error code as its reason, both
     * queued at once, so that they go out before any close of the WebSocket server's own.
     */
    private void end(final String sqlState, final String message, final int status) {
        final Session session = this.connection.get();
        if (session == null || !session.isOpen()) {
            closeSession();
            return;
        }
        synchronized (this) {
            session.sendText(NeutralMessages.sessionEnded(sqlState, message), Callback.NOOP);
            session.close(status, reason(message), Callback.NOOP);
        }
    }

    private void send(final String message) {
        final Session session = this.connection.get();
        if (session != null && session.isOpen()) {
            synchronized (this) {
                final Callback.Completable sent = new Callback.Completable();
                session.sendText(message, sent);
                sent.join();
            }
        }
    }

    /**
     * Releases what an open result holds in the database when the client sent no command for the installation's idle
     * cursor timeout (ADR-187), in order with the session's commands; a database failure while it does ends the
     * session.
     *
     * @param now the time to measure the idleness at
     */
    // [impl -> dsn~autocommit-results-stream-with-a-cursor~1]
    void releaseIdleResult(final java.time.Instant now) {
        if (this.loggedIn.get() == null || !idleAt(now)) {
            return;
        }
        this.commands.offer(() -> {
            final NeutralSession session = this.loggedIn.get();
            if (session == null || !idleAt(now)) {
                return;
            }
            try {
                final ProviderSession.IdleRelease released = session.releaseIdleResult(this.settings.idleCursorMaxBytes());
                if (released == ProviderSession.IdleRelease.CLOSED) {
                    this.prefetched.clear();
                }
                this.keeper.idleResultReleased(released);
            } catch (final ProviderException failed) {
                end(failed.sqlState(), failed.getMessage(), StatusCode.SERVER_ERROR);
            }
        });
    }

    private boolean idleAt(final java.time.Instant now) {
        return !this.lastAnswered.plus(this.settings.idleCursorTimeout()).isAfter(now);
    }

    /** @return whether the session ended, so that the connector forgets it */
    boolean closed() {
        return this.closed;
    }

    private void closeSession() {
        this.closed = true;
        final NeutralSession session = this.loggedIn.getAndSet(null);
        if (session != null) {
            session.close();
        }
        this.commands.close();
    }

    /** @return the message's error code and as much of its text as a close reason holds */
    static String reason(final String message) {
        final byte[] bytes = message.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (bytes.length <= LONGEST_CLOSE_REASON) {
            return message;
        }
        final int colon = message.indexOf(':');
        return message.substring(0, colon > 0 && colon < LONGEST_CLOSE_REASON ? colon : LONGEST_CLOSE_REASON / 4);
    }
}
