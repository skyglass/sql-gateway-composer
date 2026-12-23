package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import java.util.Objects;

import org.jmolecules.architecture.hexagonal.SecondaryAdapter;

import net.skycomposer.sgc.gateway.InstanceGroupEntryApplier;

/**
 * Applies the instance group's entries that end the log of a dropped declaration of an exclusive replicable virtual
 * schema (ADR-154), so that every peer refuses its log identity from the same entry on. The ended identities are part
 * of the write log's state, whose snapshot keeps them.
 */
@SecondaryAdapter
final class BufferedWriteLogEnds implements InstanceGroupEntryApplier {
    private final BufferedWriteLogPositions positions;

    BufferedWriteLogEnds(final BufferedWriteLogPositions positions) {
        this.positions = Objects.requireNonNull(positions, "positions must not be null");
    }

    /**
     * @param reference   the schema's reference
     * @param schema      the schema
     * @param logIdentity the log identity of the dropped declaration
     * @param time        the proposing instance's time, in epoch milliseconds
     * @return the entry's metadata
     */
    static byte[] entry(final String reference, final String schema, final String logIdentity, final long time) {
        return IntakeBatch.write(out -> {
            IntakeBatch.writeText(out, reference);
            IntakeBatch.writeText(out, schema);
            IntakeBatch.writeText(out, logIdentity);
            out.writeLong(time);
        });
    }

    @Override
    public String kind() {
        return BufferedWriteLogPositions.ENDED_KIND;
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    @Override
    public void apply(final long index, final byte[] metadata) {
        IntakeBatch.read(metadata, in -> {
            this.positions.ended(IntakeBatch.readText(in), IntakeBatch.readText(in), IntakeBatch.readText(in),
                    in.readLong());
            return index;
        });
    }

    @Override
    public byte[] snapshot() {
        return new byte[0];
    }

    @Override
    public void restore(final byte[] snapshot) {
        // the write log's positions restore the ended identities with their own snapshot
    }
}
