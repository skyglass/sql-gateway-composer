package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Objects;

import org.jmolecules.architecture.hexagonal.SecondaryAdapter;

import net.skycomposer.sgc.gateway.InstanceGroupEntryApplier;

/**
 * Applies the instance group's entries that halt a schema's log at a batch object that is missing or changed in object
 * storage, or lift the halt once the object is back, so every instance stops and goes on at the same entry and its
 * readiness names the halt (ADR-52). The halts are part of the write log's state, whose snapshot keeps them.
 */
@SecondaryAdapter
final class BufferedWriteLogHalts implements InstanceGroupEntryApplier {
    private final BufferedWriteLogPositions positions;

    BufferedWriteLogHalts(final BufferedWriteLogPositions positions) {
        this.positions = Objects.requireNonNull(positions, "positions must not be null");
    }

    /**
     * @param halt   the halt
     * @param lifted whether the entry lifts the halt
     * @return the entry's metadata
     */
    static byte[] entry(final BufferedWriteLogPositions.Halt halt, final boolean lifted) {
        return IntakeBatch.write(out -> {
            writeHalt(out, halt);
            out.writeBoolean(lifted);
        });
    }

    static void writeHalt(final DataOutputStream out, final BufferedWriteLogPositions.Halt halt) throws IOException {
        IntakeBatch.writeText(out, halt.reference());
        IntakeBatch.writeText(out, halt.schema());
        out.writeLong(halt.position());
        IntakeBatch.writeText(out, halt.objectKey());
        IntakeBatch.writeText(out, halt.damage());
    }

    static BufferedWriteLogPositions.Halt readHalt(final DataInputStream in) throws IOException {
        return new BufferedWriteLogPositions.Halt(IntakeBatch.readText(in), IntakeBatch.readText(in), in.readLong(),
                IntakeBatch.readText(in), IntakeBatch.readText(in));
    }

    @Override
    public String kind() {
        return BufferedWriteLogPositions.HALT_KIND;
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    @Override
    public void apply(final long index, final byte[] metadata) {
        IntakeBatch.read(metadata, in -> {
            this.positions.halted(readHalt(in), in.readBoolean());
            return index;
        });
    }

    @Override
    public byte[] snapshot() {
        return new byte[0];
    }

    @Override
    public void restore(final byte[] snapshot) {
        // the write log's positions restore the halts with their own snapshot
    }
}
