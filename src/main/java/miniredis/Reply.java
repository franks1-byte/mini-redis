package miniredis;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;

/** A growable output buffer that knows how to write RESP2 values. */
public final class Reply {
    private byte[] buffer = new byte[256];
    private int length;

    public int length() {
        return length;
    }

    /** Drops everything written after a mark. Used when a command fails halfway. */
    public void truncate(int mark) {
        length = mark;
    }

    public byte[] take() {
        byte[] result = Arrays.copyOf(buffer, length);
        length = 0;
        if (buffer.length > 1 << 16) {
            buffer = new byte[256];
        }
        return result;
    }

    private void raw(byte[] data) {
        if (buffer.length - length < data.length) {
            buffer = Arrays.copyOf(buffer, Math.max(buffer.length * 2, length + data.length));
        }
        System.arraycopy(data, 0, buffer, length, data.length);
        length += data.length;
    }

    private void line(String text) {
        raw((text + "\r\n").getBytes(StandardCharsets.UTF_8));
    }

    public void simple(String text) {
        line("+" + text);
    }

    public void ok() {
        simple("OK");
    }

    public void error(String message) {
        line("-" + message.replace('\r', ' ').replace('\n', ' '));
    }

    public void integer(long value) {
        line(":" + value);
    }

    public void bulk(byte[] value) {
        if (value == null) {
            nil();
            return;
        }
        line("$" + value.length);
        raw(value);
        line("");
    }

    public void bulk(Bytes value) {
        bulk(value == null ? null : value.data);
    }

    public void bulk(String value) {
        bulk(value.getBytes(StandardCharsets.UTF_8));
    }

    public void nil() {
        line("$-1");
    }

    public void nilArray() {
        line("*-1");
    }

    public void array(int size) {
        line("*" + size);
    }

    public void bulks(Collection<Bytes> values) {
        array(values.size());
        values.forEach(this::bulk);
    }
}
