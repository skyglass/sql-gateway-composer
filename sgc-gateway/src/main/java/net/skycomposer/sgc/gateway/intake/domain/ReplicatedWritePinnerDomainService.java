package net.skycomposer.sgc.gateway.intake.domain;

import java.util.Optional;

import org.jmolecules.ddd.annotation.Service;

import net.skycomposer.sgc.database.spi.RelationName;
import net.skycomposer.sgc.database.spi.SessionSettings;
import net.skycomposer.sgc.database.spi.StatementAnalysis;
import net.skycomposer.sgc.database.spi.WritePinning;
import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * Decides a write into an exclusive replicable virtual schema from its provider's rewrite
 * ({@code dom~replicated-write-pinner-domain-service~1}, ADR-154, ADR-214): a write the provider cannot pin, a value
 * it cannot keep the same, and a read of a relation outside the schema are refused; a session's value takes the
 * client's own; and a client may write only as a member, without the role's privileges, of a role that holds the
 * write's privileges on the table.
 */
@Service
public final class ReplicatedWritePinnerDomainService {
    private static final String NOT_SUPPORTED = "0A000";
    private static final String INSUFFICIENT_PRIVILEGE = "42501";

    /**
     * @param pinning       the provider's rewrite; empty when the provider cannot pin the statement
     * @param analysis      the write's analysis, with every relation it names
     * @param schema        the exclusive replicable virtual schema it writes
     * @param sessionSchema the session's schema, where a name without a schema is found
     * @param login         the client's own login
     * @param settings      the session's settings, which the pinned write keeps
     * @return the pinned write, or its refusal with the rule that refused it
     */
    // [impl -> dsn~provider-rewrites-writes-into-typed-slots~1]
    public PinDecision decide(final Optional<WritePinning> pinning, final StatementAnalysis analysis,
            final String schema, final String sessionSchema, final String login, final SessionSettings settings) {
        if (pinning.isEmpty()) {
            return refused("E-SGC-165", NOT_SUPPORTED, start -> start
                    .message("The gateway cannot keep this write into schema {{schema}} the same on every database: it "
                            + "is no single write its grammar can pin.", schema)
                    .mitigation("Send one INSERT, UPDATE, DELETE, or MERGE of the schema per statement instead.")
                    .toString());
        }
        final Optional<WritePinning.Refusal> provider = pinning.get().refusal();
        if (provider.isPresent()) {
            return new PinDecision.Refused(provider.get().rule(),
                    new Refusal(provider.get().sqlState(), provider.get().message()));
        }
        final Optional<RelationName> outside = analysis.relations().stream()
                .filter(relation -> !schema.equals(relation.schema().orElse(sessionSchema)))
                .min(java.util.Comparator.comparing(relation -> relation.schema().orElse("") + "." + relation.name()));
        if (outside.isPresent()) {
            final String named = outside.get().schema().map(found -> found + ".").orElse("") + outside.get().name();
            return refused("E-SGC-164", NOT_SUPPORTED, start -> start
                    .message("The write into schema {{schema}} reads {{relation}} outside it, whose rows may differ on "
                            + "each database.", schema, named)
                    .mitigation("Read the other schema in the client and send the values instead.").toString());
        }
        final WritePinning pinned = pinning.get();
        return new PinDecision.Pinned(new PinnedWrite(pinned.rewritten(), pinned.slots().stream()
                .map(slot -> new PinnedValue(slot.number(), slot.kind(), slot.replaces(), switch (slot.kind()) {
                    case SESSION_LOGIN -> Optional.of(login);
                    case SESSION_SCHEMA -> Optional.of(sessionSchema);
                    default -> Optional.<String>empty();
                })).toList(), pinned.target().orElseThrow(), pinned.privileges(), Route.REPLICATE, settings));
    }

    /**
     * @param pinned   the pinned write
     * @param mayWrite whether the client's login is a member, without the role's privileges, of a role that holds the
     *                 write's privileges on its table; empty when the database could not be asked
     * @param login    the client's own login
     * @return the pinned write, or its refusal
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    public PinDecision authorized(final PinDecision.Pinned pinned, final Optional<Boolean> mayWrite,
            final String login) {
        final PinnedWrite write = pinned.write();
        final String table = write.target().schema().map(found -> found + ".").orElse("") + write.target().name();
        if (mayWrite.isEmpty()) {
            return refused("E-SGC-167", "08001", start -> start
                    .message("The gateway cannot ask the reference whether {{login}} may write {{table}}.", login, table)
                    .mitigation("Send the write again; if it keeps failing, check the reference's catalog login.")
                    .toString());
        }
        if (Boolean.FALSE.equals(mayWrite.get())) {
            return refused("E-SGC-166", INSUFFICIENT_PRIVILEGE, start -> start
                    .message("{{login}} may not write {{table}} through the gateway: it is no member of a role that "
                            + "holds {{privileges}} on it.", login, table,
                            String.join(", ", new java.util.TreeSet<>(write.privileges())))
                    .mitigation("Ask the DBA to make {{login}} a member, without the role's privileges, of a role "
                            + "that holds them, as the user guide shows.", login)
                    .toString());
        }
        return pinned;
    }

    /**
     * @param mayChange whether the client's login is a member of the schema's owner role, which the gateway's apply
     *                  takes to change the schema's structure; empty when the database could not be asked
     * @param login     the client's own login
     * @param schema    the exclusive replicable virtual schema
     * @return the refusal of a structure change the login may not send; empty when it may
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    public Optional<PinDecision.Refused> structureChangeAuthorized(final Optional<Boolean> mayChange,
            final String login, final String schema) {
        if (mayChange.isEmpty()) {
            return Optional.of((PinDecision.Refused) refused("E-SGC-173", "08001", start -> start
                    .message("The gateway cannot ask the reference whether {{login}} may change the structure of "
                            + "{{schema}}.", login, schema)
                    .mitigation("Send the statement again; if it keeps failing, check the reference's catalog login.")
                    .toString()));
        }
        if (Boolean.FALSE.equals(mayChange.get())) {
            return Optional.of((PinDecision.Refused) refused("E-SGC-172", INSUFFICIENT_PRIVILEGE, start -> start
                    .message("{{login}} may not change the structure of {{schema}} through the gateway: it is no "
                            + "member of the schema's owner role.", login, schema)
                    .mitigation("Ask the DBA to make {{login}} a member, without the role's privileges, of the "
                            + "schema's owner role, as the user guide shows.", login)
                    .toString()));
        }
        return Optional.empty();
    }

    /** @return the refusal by the rule of an error code, with its message and mitigation */
    private static PinDecision refused(final String code, final String sqlState,
            final java.util.function.Function<ErrorMessage.Start, String> text) {
        return new PinDecision.Refused(code, new Refusal(sqlState, text.apply(ErrorMessage.error(code))));
    }
}
