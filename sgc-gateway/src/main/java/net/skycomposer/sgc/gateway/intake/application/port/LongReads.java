package net.skycomposer.sgc.gateway.intake.application.port;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import org.jmolecules.architecture.hexagonal.Port;


import net.skycomposer.sgc.gateway.intake.domain.LongRead;
import net.skycomposer.sgc.gateway.intake.domain.LongReadAdmission;
import net.skycomposer.sgc.gateway.intake.domain.LongReadLease;
import net.skycomposer.sgc.gateway.intake.domain.StoredLongRead;

/**
 * The long reads in a plain table of the configuration database (ADR-77, ADR-144), which every instance reads: a read
 * holds the fingerprint of its statement, never the statement.
 */
@Port
public interface LongReads {
    /**
     * Decides a submission while no other submission of the same login is decided, and stores an admitted read.
     *
     * @param login     the submitting login
     * @param reference the reference the read runs on
     * @param lease     the lease of the instance that takes an admitted read
     * @param decide    the decision on the login's reads
     * @return the decision
     */
    LongReadAdmission.Admission admit(String login, String reference, LongReadLease lease,
            Function<List<LongRead>, LongReadAdmission.Admission> decide);

    /**
     * @param queryId the query ID
     * @return the read, if the gateway knows it
     */
    Optional<StoredLongRead> find(String queryId);

    /**
     * Stores a read's progress unless the read already ended in the table, such as by a cancellation.
     *
     * @param read    the read
     * @param columns its result's columns, empty unless it completed
     * @return whether it was stored
     */
    boolean save(LongRead read, List<String> columns);

    /**
     * Renews the leases of an instance's running reads.
     *
     * @param instance the instance
     * @param until    the end of the renewed lease
     * @param running  the reads the instance runs
     * @return those of them that ended meanwhile, such as by a cancellation
     */
    List<String> renew(String instance, Instant until, Collection<String> running);

    /**
     * @param now the time now
     * @return the reads that did not end and whose lease ended
     */
    List<StoredLongRead> lapsed(Instant now);

    /**
     * @param before the end of a result's time to live
     * @return the completed reads that completed before it
     */
    List<StoredLongRead> completedBefore(Instant before);

    /** @return the ended reads whose result table may still exist */
    List<StoredLongRead> undropped();

    /** @param queryId the read whose result table was dropped */
    void dropped(String queryId);
}
