package net.skycomposer.sgc.database.spi;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/**
 * Reads the structures of a reference database through a session of its catalog login, which has no data rights
 * (ADR-206), for the checks of a write before it is buffered (ADR-208).
 */
public interface StructureCatalog {

    /**
     * @param session a session of the catalog login
     * @param schema  the schema
     * @return whether the schema exists
     * @throws ProviderException when the database cannot answer
     */
    boolean schemaExists(ProviderSession session, String schema) throws ProviderException;

    /**
     * @param session a session of the catalog login
     * @param role    a login of the gateway's own, such as its apply login
     * @param schema  the schema
     * @return whether the role may use the schema and insert, update, and delete in every table of it; {@code false}
     *         when the provider cannot tell, so that nothing is written without the DBA's grants
     * @throws ProviderException when the database cannot answer
     */
    default boolean mayWrite(final ProviderSession session, final String role, final String schema)
            throws ProviderException {
        return false;
    }

    /**
     * @param session a session of the catalog login
     * @param schema  the schema
     * @return the grants on the schema's tables of every login role that may use it, as the database resolves them;
     *         empty when the provider cannot tell, so that every asynchronous write of the schema is refused
     * @throws ProviderException when the database cannot answer
     */
    default Optional<SchemaGrants> grants(final ProviderSession session, final String schema) throws ProviderException {
        return Optional.empty();
    }

    /**
     * @param session    a session of the catalog login
     * @param schema     the schema, which exists
     * @param declarer   the role that declares the schema
     * @param onlyWriter the login that alone may write the schema, the database's apply login
     * @return whether the declarer may declare the schema, how many relations it holds, and which logins besides
     *         {@code onlyWriter} may write it, as the database resolves their privileges; empty when the provider
     *         cannot tell, so that the schema is not declared exclusive
     * @throws ProviderException when the database cannot answer
     */
    default Optional<SchemaWriters> writers(final ProviderSession session, final String schema, final String declarer,
            final String onlyWriter) throws ProviderException {
        return Optional.empty();
    }

    /**
     * Whether a client may write a table of an exclusive replicable virtual schema through the gateway (ADR-154): its
     * login is a direct member, without the role's privileges, of a role that holds every privilege the write needs on
     * the table.
     *
     * @param session    a session of the catalog login
     * @param login      the client's own login
     * @param table      the table the write changes, with its schema
     * @param privileges the privileges the write needs, such as {@code INSERT}
     * @return whether the client may write it; {@code false} when the provider cannot tell
     * @throws ProviderException when the database cannot answer
     */
    default boolean writesThroughGateway(final ProviderSession session, final String login, final RelationName table,
            final Set<String> privileges) throws ProviderException {
        return false;
    }

    /**
     * Whether a client may change the structure of an exclusive replicable virtual schema through the gateway (ADR-154):
     * its login is a member of the schema's owner role, which the gateway's apply takes for the change.
     *
     * @param session a session of the catalog login
     * @param login   the client's own login
     * @param schema  the schema
     * @return whether the client may change it; {@code false} when the provider cannot tell
     * @throws ProviderException when the database cannot answer
     */
    default boolean changesStructureThroughGateway(final ProviderSession session, final String login,
            final String schema) throws ProviderException {
        return false;
    }

    /**
     * Who may write a schema, for its exclusive declaration (ADR-154, ADR-173).
     *
     * @param declarerMayDeclare whether the declarer is a member of the schema's owner role
     * @param relations          how many relations the schema holds
     * @param otherWriters       the logins, other than the only writer, the superusers, and the logins that may act
     *                           as the only writer, that own the schema, hold a write privilege on it or its tables,
     *                           also inherited, or may take a role that does
     */
    record SchemaWriters(boolean declarerMayDeclare, int relations, Set<String> otherWriters) {
        /** Copies the writers. */
        public SchemaWriters {
            otherWriters = Set.copyOf(otherWriters);
        }
    }

    /**
     * @param session a session of the catalog login
     * @param schema  the relation's schema
     * @param name    the relation's name
     * @return the relation with its columns, or empty when the schema has no relation of that name
     * @throws ProviderException when the database cannot answer
     */
    Optional<RelationStructure> relation(ProviderSession session, String schema, String name) throws ProviderException;

    /**
     * @param session a session of the catalog login
     * @param schema  the functions' schema
     * @param name    the functions' name
     * @return the arities of every function of that name in the schema; empty when there is none
     * @throws ProviderException when the database cannot answer
     */
    List<FunctionArity> functions(ProviderSession session, String schema, String name) throws ProviderException;

    /**
     * @param session a session of the catalog login
     * @param schema  the type's schema
     * @param name    the type's name
     * @return whether the schema has a type of that name, which a call with one argument may convert to
     * @throws ProviderException when the database cannot answer
     */
    boolean typeExists(ProviderSession session, String schema, String name) throws ProviderException;

    /**
     * @param session a session of the catalog login
     * @return which types the database assigns to which in a write; empty when the provider does not say, so that no
     *         expression is refused for its type
     * @throws ProviderException when the database cannot answer
     */
    default Optional<TypeAssignments> assignments(final ProviderSession session) throws ProviderException {
        return Optional.empty();
    }

    /**
     * @param column  the type of the column a literal is written to
     * @param literal the literal's text, without quotes
     * @return the SQLSTATE with which the database certainly refuses the literal for the column in every session;
     *         empty when it may take it, or when the rule depends on the session
     */
    default Optional<String> literalRefusal(final ColumnType column, final String literal) {
        return Optional.empty();
    }

    /**
     * A relation and its columns.
     *
     * @param schema            its schema
     * @param name              its name
     * @param columns           the names of its columns
     * @param compositeColumns  the columns whose values have fields, which a call with one argument may select
     * @param types             the type of each column the catalog could describe
     */
    record RelationStructure(String schema, String name, Set<String> columns, Set<String> compositeColumns,
            Map<String, ColumnType> types) {
        /** Copies the columns. */
        public RelationStructure {
            columns = Set.copyOf(columns);
            compositeColumns = Set.copyOf(compositeColumns);
            types = Map.copyOf(types);
        }

        /**
         * @param schema           its schema
         * @param name             its name
         * @param columns          the names of its columns
         * @param compositeColumns the columns whose values have fields
         */
        public RelationStructure(final String schema, final String name, final Set<String> columns,
                final Set<String> compositeColumns) {
            this(schema, name, columns, compositeColumns, Map.of());
        }
    }

    /** What kind of values a type holds, as far as the checks of a write need to know. */
    enum TypeCategory {
        /** numbers, which arithmetic yields */
        NUMERIC,
        /** strings, which take a value of every type */
        STRING,
        /** truth values */
        BOOLEAN,
        /** dates, times, and intervals */
        DATETIME,
        /** every other kind */
        OTHER
    }

    /**
     * The type of a column; for a domain, the type it is based on.
     *
     * @param schema   the type's schema
     * @param name     the type's name
     * @param category what kind of values it holds
     * @param length   the most characters a string of it holds, when it has a limit
     */
    record ColumnType(String schema, String name, TypeCategory category, OptionalInt length) {
        /** @return the type's name with its schema */
        public String qualifiedName() {
            return this.schema + "." + this.name;
        }
    }

    /**
     * Which types the database assigns to which in a write.
     *
     * @param casts        the pairs of a source type and a target type the database converts on assignment, each
     *                     type's name with its schema
     * @param numericTypes the types of numbers, which arithmetic yields
     */
    record TypeAssignments(Set<Cast> casts, Set<String> numericTypes) {
        /** Copies the sets. */
        public TypeAssignments {
            casts = Set.copyOf(casts);
            numericTypes = Set.copyOf(numericTypes);
        }

        /**
         * @param source the type of an expression, with its schema
         * @param target the type of its column
         * @return whether the database assigns a value of the source type to the column
         */
        public boolean assignable(final String source, final ColumnType target) {
            return source.equals(target.qualifiedName()) || target.category() == TypeCategory.STRING
                    || this.casts.contains(new Cast(source, target.qualifiedName()));
        }

        /**
         * @param target the type of a column
         * @return whether the database assigns a value of some type of numbers to the column
         */
        public boolean takesSomeNumber(final ColumnType target) {
            return this.numericTypes.stream().anyMatch(type -> assignable(type, target));
        }

        /**
         * A conversion on assignment.
         *
         * @param source the source type, with its schema
         * @param target the target type, with its schema
         */
        public record Cast(String source, String target) {
        }
    }

    /**
     * How many arguments a function takes.
     *
     * @param arguments its parameters
     * @param defaults  how many of them have a default
     * @param variadic  whether its last parameter is {@code VARIADIC}
     */
    record FunctionArity(int arguments, int defaults, boolean variadic) {
        /**
         * @param count the number of arguments of a call
         * @return whether the function accepts that many arguments
         */
        public boolean accepts(final int count) {
            final int required = this.arguments - this.defaults;
            return count >= required && (this.variadic || count <= this.arguments);
        }
    }
}
