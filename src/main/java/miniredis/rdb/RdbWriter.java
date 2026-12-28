package miniredis.rdb;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import miniredis.Bytes;
import miniredis.Database;
import miniredis.HashValue;
import miniredis.Keyspace;
import miniredis.ListValue;
import miniredis.SetValue;
import miniredis.SortedSet;

/**
 * Writes RDB version 9 with the plain, unpacked encodings. Redis 5 and later load them and convert to the
 * compact forms by themselves.
 */
public final class RdbWriter {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private RdbWriter() {
    }

    public static byte[] write(Keyspace keyspace) {
        RdbWriter writer = new RdbWriter();
        writer.out.writeBytes("REDIS0009".getBytes(StandardCharsets.US_ASCII));
        for (int i = 0; i < Keyspace.DATABASES; i++) {
            writer.database(i, keyspace.database(i));
        }
        writer.out.write(0xFF);
        byte[] body = writer.out.toByteArray();
        writer.little(8).putLong(Crc64.of(body, body.length));
        writer.flush();
        return writer.out.toByteArray();
    }

    private ByteBuffer scratch;

    private ByteBuffer little(int size) {
        scratch = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        return scratch;
    }

    private void flush() {
        out.writeBytes(scratch.array());
    }

    private void database(int index, Database database) {
        var keys = database.keys();
        if (keys.isEmpty()) {
            return;
        }
        out.write(0xFE);
        length(index);
        for (Bytes key : keys) {
            long expiry = database.expiry(key);
            if (expiry >= 0) {
                out.write(0xFC);
                little(8).putLong(expiry);
                flush();
            }
            entry(key, database.get(key));
        }
    }

    private void entry(Bytes key, Object value) {
        switch (value) {
            case Bytes text -> {
                begin(0, key);
                string(text);
            }
            case ListValue list -> {
                begin(1, key);
                length(list.size());
                list.forEach(this::string);
            }
            case SetValue set -> {
                begin(2, key);
                length(set.size());
                set.forEach(this::string);
            }
            case HashValue hash -> {
                begin(4, key);
                length(hash.size());
                hash.forEach((field, item) -> {
                    string(field);
                    string(item);
                });
            }
            case SortedSet set -> {
                begin(5, key);
                length(set.size());
                for (SortedSet.Node node = set.first(); node != null; node = node.next()) {
                    string(node.member);
                    little(8).putDouble(node.score);
                    flush();
                }
            }
            case null, default -> { } // expired between listing the keys and reading this one
        }
    }

    private void begin(int type, Bytes key) {
        out.write(type);
        string(key);
    }

    private void string(Bytes text) {
        length(text.data.length);
        out.writeBytes(text.data);
    }

    private void length(int value) {
        if (value < 1 << 6) {
            out.write(value);
        } else if (value < 1 << 14) {
            out.write(0x40 | value >> 8);
            out.write(value);
        } else {
            out.write(0x80);
            out.writeBytes(ByteBuffer.allocate(4).putInt(value).array());
        }
    }
}
