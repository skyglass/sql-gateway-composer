package net.skycomposer.sgc.database.spi;

/**
 * Marks the commits of a session of the gateway's own, so that the database's log tells them from direct writes
 * (ADR-212, ADR-213): a change the capture reports without the gateway's mark was made past the gateway.
 */
public interface OwnCommitMarker {
    /**
     * Marks every later commit of the session; the database may let only one session hold a mark at a time.
     *
     * @param session a session of the gateway's own login, such as its apply login
     * @param mark    the gateway's mark, a lower-case identifier
     * @throws ProviderException when the database refuses it, as when another session holds the mark
     */
    void mark(ProviderSession session, String mark) throws ProviderException;

    /**
     * Removes the session's mark, so that its later commits are no longer the gateway's.
     *
     * @param session the marked session
     * @throws ProviderException when the database refuses it
     */
    void unmark(ProviderSession session) throws ProviderException;
}
