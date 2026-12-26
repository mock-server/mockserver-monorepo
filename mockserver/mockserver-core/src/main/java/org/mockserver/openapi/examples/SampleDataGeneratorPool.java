package org.mockserver.openapi.examples;

import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * A bounded pool of {@link SampleDataGenerator}s, so a generation run reuses one instead of building a new
 * {@code Faker}. A taken generator belongs to one run until it is given back, and the pool keeps at most a fixed
 * number, dropping the rest. It is a static field of a webapp class, not a thread local, so a redeployed WAR can unload
 * it, and it stays bounded however many threads, virtual or not, generate.
 */
final class SampleDataGeneratorPool {

    static final SampleDataGeneratorPool SHARED = new SampleDataGeneratorPool(64);

    // a fixed array of slots, so taking and giving back a generator allocates nothing
    private final AtomicReferenceArray<SampleDataGenerator> slots;

    SampleDataGeneratorPool(int capacity) {
        this.slots = new AtomicReferenceArray<>(capacity);
    }

    /**
     * @return a generator that produces what {@code new SampleDataGenerator(seed)} would: a pooled one reseeded, or a
     * new one when the pool is empty
     */
    SampleDataGenerator take(long seed) {
        int capacity = slots.length();
        int start = firstSlot(capacity);
        for (int i = 0; i < capacity; i++) {
            int slot = (start + i) % capacity;
            SampleDataGenerator generator = slots.get(slot);
            if (generator != null && slots.compareAndSet(slot, generator, null)) {
                generator.reseed(seed);
                return generator;
            }
        }
        return new SampleDataGenerator(seed);
    }

    /**
     * Gives back a generator that its run no longer uses; it is dropped when the pool is full.
     */
    void giveBack(SampleDataGenerator generator) {
        int capacity = slots.length();
        int start = firstSlot(capacity);
        for (int i = 0; i < capacity; i++) {
            int slot = (start + i) % capacity;
            if (slots.get(slot) == null && slots.compareAndSet(slot, null, generator)) {
                return;
            }
        }
    }

    int size() {
        int size = 0;
        for (int slot = 0; slot < slots.length(); slot++) {
            if (slots.get(slot) != null) {
                size++;
            }
        }
        return size;
    }

    // threads start at different slots, so they rarely contend for one
    private static int firstSlot(int capacity) {
        return Math.floorMod(System.identityHashCode(Thread.currentThread()), capacity);
    }
}
