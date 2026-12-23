package net.skycomposer.sgc.gateway;

import java.util.List;
import java.util.Map;

import org.jmolecules.architecture.hexagonal.Port;

/**
 * The databases of each exclusive replicable virtual schema, which follow its transaction log (ADR-154). It is shared
 * support: the statement intake, which keeps the declarations, implements it, and the log apply reads it.
 */
@Port
public interface ExclusiveSchemaDatabases {

    /**
     * @return the databases of each declared exclusive replicable virtual schema, by schema, its reference first and
     *         then its subscribers in the declaration's order
     */
    Map<String, List<String>> databases();
}
