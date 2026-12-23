package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The last batches this instance uploaded, kept in its memory, from which the apply of an exclusive replicable virtual
 * schema's reference reads them without a round trip to object storage; every other database reads and checks the
 * object instead. It is only a cache: a batch it no longer holds is read from object storage.
 */
final class UploadedBatches {
    private static final int KEPT = 8;

    private final Map<String, IntakeBatch> batches = new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(final Map.Entry<String, IntakeBatch> eldest) {
            return size() > KEPT;
        }
    };

    /** @param batch a batch this instance uploaded and the instance group committed */
    synchronized void put(final IntakeBatch batch) {
        this.batches.put(batch.objectKey(), batch);
    }

    /**
     * @param objectKey a batch object's key
     * @return the batch, while this instance still holds it
     */
    synchronized Optional<IntakeBatch> get(final String objectKey) {
        return Optional.ofNullable(this.batches.get(objectKey));
    }
}
