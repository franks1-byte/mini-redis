package miniredis;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Turns a TCP byte stream into commands. TCP does not keep message boundaries, so a read may hold half a
 * command or ten of them. The parser keeps its place between calls and never rescans finished arguments.
 */
public final class RequestParser {
    private static final int MAX_ARGUMENTS = 1024 * 1024;
    private static final int MAX_BULK = 512 * 1024 * 1024;
    private static final int MAX_LINE = 64 * 1024;

    private byte[] buffer = new byte[4096];
    private int start;
    private int end;

    private byte[][] arguments;
    private int filled;
    private int bulkLength = -1;

    /** Thrown when the client breaks the protocol. The connection cannot be used after this. */
    public static final class ProtocolException extends Exception {
        ProtocolException(String message) {
            super(message);
        }
    }

    public void feed(ByteBuffer input) {
        int incoming = input.remaining();
        if (start == end) {
            start = 0;
            end = 0;
            if (buffer.length > 1 << 20) {
                buffer = new byte[4096]; // do not hold on to the space of one huge value
            }
        }
        if (buffer.length - end < incoming) {
            int used = end - start;
            byte[] target = used + incoming > buffer.length
                    ? new byte[Math.max(buffer.length * 2, used + incoming)] : buffer;
            System.arraycopy(buffer, start, target, 0, used);
            buffer = target;
            start = 0;
            end = used;
        }
        input.get(buffer, end, incoming);
        end += incoming;
    }

    /** Returns the next full command, or null when more bytes are needed. */
    public byte[][] next() throws ProtocolException {
        while (arguments == null) {
            if (start == end) {
                return null;
            }
            boolean array = buffer[start] == '*';
            String line = readLine();
            if (line == null) {
                return null;
            }
            if (!array) {
                byte[][] inline = inline(line);
                if (inline.length > 0) {
                    return inline;
                }
                continue;
            }
            long count = number(line, "invalid multibulk length");
            if (count > MAX_ARGUMENTS) {
                throw new ProtocolException("invalid multibulk length");
            }
            if (count > 0) {
                arguments = new byte[(int) Math.min(count, 16)][];
                expected = (int) count;
                filled = 0;
            }
        }
        while (filled < expected) {
            if (bulkLength < 0) {
                if (start < end && buffer[start] != '$') {
                    throw new ProtocolException("expected '$', got '" + (char) (buffer[start] & 0xFF) + "'");
                }
                String line = readLine();
                if (line == null) {
                    return null;
                }
                long size = number(line, "invalid bulk length");
                if (size < 0 || size > MAX_BULK) {
                    throw new ProtocolException("invalid bulk length");
                }
                bulkLength = (int) size;
            }
            if (end - start < bulkLength + 2) {
                return null;
            }
            if (filled == arguments.length) {
                // Grow as data arrives, so "*1048576" alone does not reserve memory.
                arguments = Arrays.copyOf(arguments, Math.min(expected, filled * 2));
            }
            arguments[filled++] = Arrays.copyOfRange(buffer, start, start + bulkLength);
            start += bulkLength + 2;
            bulkLength = -1;
        }
        byte[][] done = arguments;
        arguments = null;
        return done;
    }

    private int expected;

    private String readLine() throws ProtocolException {
        for (int i = start; i < end; i++) {
            if (buffer[i] == '\n') {
                int stop = i > start && buffer[i - 1] == '\r' ? i - 1 : i;
                String line = new String(buffer, start, stop - start, StandardCharsets.ISO_8859_1);
                start = i + 1;
                return line;
            }
        }
        if (end - start > MAX_LINE) {
            throw new ProtocolException("too big inline request");
        }
        return null;
    }

    private static long number(String line, String problem) throws ProtocolException {
        try {
            return Long.parseLong(line.substring(1));
        } catch (NumberFormatException e) {
            throw new ProtocolException(problem);
        }
    }

    /** Plain text commands, for people typing into telnet or nc. */
    private static byte[][] inline(String line) throws ProtocolException {
        List<byte[]> words = new ArrayList<>();
        int i = 0;
        while (i < line.length()) {
            if (Character.isWhitespace(line.charAt(i))) {
                i++;
                continue;
            }
            StringBuilder word = new StringBuilder();
            char quote = 0;
            for (; i < line.length(); i++) {
                char c = line.charAt(i);
                if (quote == 0 && Character.isWhitespace(c)) {
                    break;
                } else if (quote == 0 && (c == '"' || c == '\'')) {
                    quote = c;
                } else if (c == quote) {
                    quote = 0;
                } else {
                    word.append(c);
                }
            }
            if (quote != 0) {
                throw new ProtocolException("unbalanced quotes in request");
            }
            words.add(word.toString().getBytes(StandardCharsets.ISO_8859_1));
        }
        return words.toArray(new byte[0][]);
    }
}
