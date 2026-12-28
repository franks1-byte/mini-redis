package miniredis;

import java.util.Iterator;
import java.util.NoSuchElementException;

/** A ring buffer: O(1) push and pop at both ends, and O(1) access by position. */
public final class ListValue implements Iterable<Bytes> {
    private Bytes[] ring = new Bytes[8];
    private int head;
    private int size;

    public int size() {
        return size;
    }

    private int slot(int index) {
        return (head + index) & (ring.length - 1);
    }

    public Bytes get(int index) {
        return ring[slot(index)];
    }

    public void set(int index, Bytes value) {
        ring[slot(index)] = value;
    }

    private void grow() {
        if (size == ring.length) {
            Bytes[] bigger = new Bytes[ring.length * 2];
            for (int i = 0; i < size; i++) {
                bigger[i] = get(i);
            }
            ring = bigger;
            head = 0;
        }
    }

    public void pushFirst(Bytes value) {
        grow();
        head = (head - 1) & (ring.length - 1);
        ring[head] = value;
        size++;
    }

    public void pushLast(Bytes value) {
        grow();
        ring[slot(size++)] = value;
    }

    public Bytes popFirst() {
        Bytes value = ring[head];
        ring[head] = null;
        head = slot(1);
        size--;
        return value;
    }

    public Bytes popLast() {
        int last = slot(--size);
        Bytes value = ring[last];
        ring[last] = null;
        return value;
    }

    @Override
    public Iterator<Bytes> iterator() {
        return new Iterator<>() {
            private int next;

            @Override
            public boolean hasNext() {
                return next < size;
            }

            @Override
            public Bytes next() {
                if (next >= size) {
                    throw new NoSuchElementException();
                }
                return get(next++);
            }
        };
    }
}
