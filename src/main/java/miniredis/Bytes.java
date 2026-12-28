package miniredis;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** An immutable byte string. Redis keys and values are binary, so String is not safe for them. */
public final class Bytes implements Comparable<Bytes> {
    public final byte[] data;
    private final int hash;

    public Bytes(byte[] data) {
        this.data = data;
        this.hash = Arrays.hashCode(data);
    }

    public static Bytes of(String text) {
        return new Bytes(text.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Bytes b && hash == b.hash && Arrays.equals(data, b.data);
    }

    @Override
    public int hashCode() {
        return hash;
    }

    /** Orders by unsigned byte value, the same as memcmp. */
    @Override
    public int compareTo(Bytes other) {
        return Arrays.compareUnsigned(data, other.data);
    }

    @Override
    public String toString() {
        return new String(data, StandardCharsets.UTF_8);
    }
}
