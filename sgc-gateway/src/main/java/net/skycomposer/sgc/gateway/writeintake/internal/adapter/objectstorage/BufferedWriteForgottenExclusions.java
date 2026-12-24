package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.jmolecules.architecture.hexagonal.SecondaryAdapter;

import net.skycomposer.sgc.gateway.InstanceGroupEntryApplier;

/**
 * Applies the instance group's entries that forget the reference's exclusions of dead letters deleted after their
 * retention, so every instance forgets them at the same entry (ADR-52). The exclusions are part of the write log's
 * state, whose snapshot keeps them.
 */
@SecondaryAdapter
final class BufferedWriteForgottenExclusions implements InstanceGroupEntryApplier {
    private final BufferedWriteLogPositions positions;

    BufferedWriteForgottenExclusions(final BufferedWriteLogPositions positions) {
        this.positions = Objects.requireNonNull(positions, "positions must not be null");
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @param forgotten the positions of the deleted dead letters
     * @return the entry's metadata
     */
    static byte[] entry(final String reference, final String schema, final List<Long> forgotten) {
        return IntakeBatch.write(out -> {
            IntakeBatch.writeText(out, reference);
            IntakeBatch.writeText(out, schema);
            out.writeInt(forgotten.size());
            for (final long position : forgotten) {
                out.writeLong(position);
            }
        });
    }

    @Override
    public String kind() {
        return BufferedWriteLogPositions.FORGOTTEN_KIND;
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    @Override
    public void apply(final long index, final byte[] metadata) {
        IntakeBatch.read(metadata, in -> {
            final String reference = IntakeBatch.readText(in);
            final String schema = IntakeBatch.readText(in);
            final int count = in.readInt();
            final List<Long> forgotten = new ArrayList<>(count);
            for (int number = 0; number < count; ++number) {
                forgotten.add(in.readLong());
            }
            this.positions.forgotten(reference, schema, forgotten);
            return index;
        });
    }

    @Override
    public byte[] snapshot() {
        return new byte[0];
    }

    @Override
    public void restore(final byte[] snapshot) {
        // the write log's positions restore the exclusions with their own snapshot
    }
}
