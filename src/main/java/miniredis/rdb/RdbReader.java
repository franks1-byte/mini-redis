package miniredis.rdb;

import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import miniredis.Bytes;
import miniredis.HashValue;
import miniredis.Keyspace;
import miniredis.ListValue;
import miniredis.SetValue;
import miniredis.SortedSet;

/**
 * Loads a dump.rdb written by real Redis or by RdbWriter, up to RDB version 12. What version 12 added, an
 * expiry on single hash fields, is refused by its type number.
 */
public final class RdbReader {
    private static final int MAX_VERSION = 12;

    private final ByteBuffer in;
    private final Keyspace keyspace;

    private RdbReader(byte[] data, Keyspace keyspace) {
        this.in = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        this.keyspace = keyspace;
    }

    public static void read(byte[] data, Keyspace keyspace) throws IOException {
        try {
            new RdbReader(data, keyspace).run();
        } catch (BufferUnderflowException | IndexOutOfBoundsException | IllegalArgumentException
                 | NegativeArraySizeException e) {
            throw new IOException("the dump file is cut short or corrupt", e);
        }
    }

    private void run() throws IOException {
        byte[] magic = take(9);
        String header = new String(magic, StandardCharsets.US_ASCII);
        if (!header.matches("REDIS\\d{4}")) {
            throw new IOException("this is not a Redis dump file");
        }
        int version = Integer.parseInt(header.substring(5));
        if (version > MAX_VERSION) {
            throw new IOException("RDB version " + version + " is newer than this reader supports");
        }
        int database = 0;
        long expiry = -1;
        while (true) {
            int code = in.get() & 0xFF;
            switch (code) {
                case 0xFA -> { // information about the server that wrote the file
                    string();
                    string();
                }
                case 0xFB -> { // hash table sizes, only a hint
                    length();
                    length();
                }
                case 0xFC -> expiry = in.getLong();
                case 0xFD -> expiry = in.getInt() * 1000L;
                case 0xF8 -> length(); // idle time, for LRU eviction
                case 0xF9 -> in.get(); // access frequency, for LFU eviction
                case 0xFE -> {
                    database = (int) length();
                    if (database >= Keyspace.DATABASES) {
                        throw new IOException("the dump uses database " + database);
                    }
                }
                case 0xFF -> {
                    checksum(version);
                    return;
                }
                default -> {
                    Bytes key = string();
                    Object value = value(code, key);
                    if (expiry < 0 || expiry > System.currentTimeMillis()) {
                        keyspace.database(database).put(key, value);
                        if (expiry >= 0) {
                            keyspace.database(database).expireAt(key, expiry);
                        }
                    }
                    expiry = -1;
                }
            }
        }
    }

    private void checksum(int version) throws IOException {
        if (version >= 5) {
            int end = in.position();
            long stored = in.getLong();
            // Redis writes 0 when checksums are turned off.
            if (stored != 0 && stored != Crc64.of(in.array(), end)) {
                throw new IOException("the dump file checksum does not match");
            }
        }
    }

    private byte[] take(int count) {
        if (count > in.remaining()) {
            throw new BufferUnderflowException();
        }
        byte[] data = new byte[count];
        in.get(data);
        return data;
    }

    private long length() throws IOException {
        int head = in.get() & 0xFF;
        if (head >> 6 == 3) {
            throw new IOException("expected a length");
        }
        return length(head);
    }

    /** The top two bits of the first byte say how the length is stored. */
    private long length(int head) throws IOException {
        long value = switch (head >> 6) {
            case 0 -> head & 0x3F;
            case 1 -> (head & 0x3F) << 8 | in.get() & 0xFF;
            default -> head == 0x80 ? Integer.reverseBytes(in.getInt()) & 0xFFFFFFFFL
                    : Long.reverseBytes(in.getLong());
        };
        if (value < 0 || value > Integer.MAX_VALUE) {
            throw new IOException("bad length " + value);
        }
        return value;
    }

    private Bytes string() throws IOException {
        int head = in.get() & 0xFF;
        return switch (head) {
            case 0xC0 -> Bytes.of(Integer.toString(in.get()));
            case 0xC1 -> Bytes.of(Integer.toString(in.getShort()));
            case 0xC2 -> Bytes.of(Integer.toString(in.getInt()));
            case 0xC3 -> {
                int packed = (int) length();
                int size = (int) length();
                yield new Bytes(Packed.lzf(take(packed), size));
            }
            default -> new Bytes(take((int) length(head)));
        };
    }

    private Object value(int type, Bytes key) throws IOException {
        return switch (type) {
            case 0 -> string();
            case 1 -> {
                ListValue list = new ListValue();
                for (long n = length(); n > 0; n--) {
                    list.pushLast(string());
                }
                yield list;
            }
            case 2 -> {
                SetValue set = new SetValue();
                for (long n = length(); n > 0; n--) {
                    set.add(string());
                }
                yield set;
            }
            case 3, 5 -> {
                SortedSet set = new SortedSet();
                for (long n = length(); n > 0; n--) {
                    Bytes member = string();
                    set.put(member, type == 5 ? in.getDouble() : oldScore());
                }
                yield set;
            }
            case 4 -> {
                HashValue hash = new HashValue();
                for (long n = length(); n > 0; n--) {
                    hash.put(string(), string());
                }
                yield hash;
            }
            case 10 -> list(Packed.ziplist(string().data));
            case 11 -> set(Packed.intset(string().data));
            case 12 -> sortedSet(Packed.ziplist(string().data));
            case 13 -> hash(Packed.ziplist(string().data));
            case 14 -> {
                ListValue list = new ListValue();
                for (long n = length(); n > 0; n--) {
                    Packed.ziplist(string().data).forEach(list::pushLast);
                }
                yield list;
            }
            case 16 -> hash(Packed.listpack(string().data));
            case 17 -> sortedSet(Packed.listpack(string().data));
            case 18 -> {
                ListValue list = new ListValue();
                for (long n = length(); n > 0; n--) {
                    // 1 is a single value too big to pack, 2 is a listpack
                    if (length() == 1) {
                        list.pushLast(string());
                    } else {
                        Packed.listpack(string().data).forEach(list::pushLast);
                    }
                }
                yield list;
            }
            case 20 -> set(Packed.listpack(string().data));
            default -> throw new IOException("key '" + key + "' has type " + type
                    + ", which is not supported (streams, modules and hash fields that expire are not)");
        };
    }

    private double oldScore() throws IOException {
        int size = in.get() & 0xFF;
        return switch (size) {
            case 253 -> Double.NaN;
            case 254 -> Double.POSITIVE_INFINITY;
            case 255 -> Double.NEGATIVE_INFINITY;
            default -> Packed.score(new Bytes(take(size)));
        };
    }

    private static ListValue list(List<Bytes> items) {
        ListValue list = new ListValue();
        items.forEach(list::pushLast);
        return list;
    }

    private static SetValue set(List<Bytes> items) {
        SetValue set = new SetValue();
        set.addAll(items);
        return set;
    }

    private static HashValue hash(List<Bytes> items) {
        HashValue hash = new HashValue();
        for (int i = 0; i < items.size(); i += 2) {
            hash.put(items.get(i), items.get(i + 1));
        }
        return hash;
    }

    private static SortedSet sortedSet(List<Bytes> items) throws IOException {
        SortedSet set = new SortedSet();
        for (int i = 0; i < items.size(); i += 2) {
            set.put(items.get(i), Packed.score(items.get(i + 1)));
        }
        return set;
    }
}
