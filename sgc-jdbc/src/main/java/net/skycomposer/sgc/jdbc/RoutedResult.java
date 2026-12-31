package net.skycomposer.sgc.jdbc;

import java.util.OptionalLong;

/**
 * A result of the gateway's driver that tells which writes it includes: a read of an exclusive replicable virtual
 * schema names its read boundary, the applied position of the database that answered it, so an application sees that
 * it includes every write up to that position of the schema's transaction log. Get it with
 * {@code resultSet.unwrap(RoutedResult.class)}.
 */
public interface RoutedResult {
    /** @return the read boundary of a read of an exclusive replicable virtual schema; empty for any other result */
    OptionalLong readBoundary();
}
