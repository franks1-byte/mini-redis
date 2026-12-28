package miniredis.rdb;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import miniredis.Bytes;

/**
 * Decoders for the compact encodings Redis uses for small collections. In memory they are one flat byte
 * array with no pointers, and the RDB file holds a straight copy of that array.
 */
final class Packed {
    private Packed() {
    }

    private static ByteBuffer little(byte[] data) {
        return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static Bytes number(long value) {
        return Bytes.of(Long.toString(value));
    }

    private static Bytes text(ByteBuffer in, int length) {
        byte[] data = new byte[length];
        in.get(data);
        return new Bytes(data);
    }

    private static long int24(ByteBuffer in) {
        return (in.getShort() & 0xFFFF) | (long) in.get() << 16;
    }

    /** Set of integers: element width, count, then the sorted values. */
    static List<Bytes> intset(byte[] data) throws IOException {
        ByteBuffer in = little(data);
        int width = in.getInt();
        int count = in.getInt();
        List<Bytes> result = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            result.add(number(switch (width) {
                case 2 -> in.getShort();
                case 4 -> in.getInt();
                case 8 -> in.getLong();
                default -> throw new IOException("bad intset width " + width);
            }));
        }
        return result;
    }

    /** Listpack, used since Redis 7. Each entry ends with its own length, so it can be read backwards. */
    static List<Bytes> listpack(byte[] data) throws IOException {
        ByteBuffer in = little(data);
        in.position(6); // total bytes (4) and element count (2)
        List<Bytes> result = new ArrayList<>();
        while (true) {
            int start = in.position();
            int head = in.get() & 0xFF;
            if (head == 0xFF) {
                return result;
            }
            if (head < 0x80) {
                result.add(number(head));
            } else if (head < 0xC0) {
                result.add(text(in, head & 0x3F));
            } else if (head < 0xE0) {
                int raw = (head & 0x1F) << 8 | in.get() & 0xFF;
                result.add(number(raw >= 1 << 12 ? raw - (1 << 13) : raw));
            } else if (head < 0xF0) {
                result.add(text(in, (head & 0x0F) << 8 | in.get() & 0xFF));
            } else {
                result.add(switch (head) {
                    case 0xF0 -> text(in, in.getInt());
                    case 0xF1 -> number(in.getShort());
                    case 0xF2 -> number(int24(in));
                    case 0xF3 -> number(in.getInt());
                    case 0xF4 -> number(in.getLong());
                    default -> throw new IOException("bad listpack entry " + head);
                });
            }
            int length = in.position() - start;
            int lengthBytes = 1;
            for (long limit = 128; length >= limit && lengthBytes < 5; limit *= 128) {
                lengthBytes++;
            }
            in.position(in.position() + lengthBytes);
        }
    }

    /** Ziplist, the format before listpack. Each entry starts with the length of the one before it. */
    static List<Bytes> ziplist(byte[] data) throws IOException {
        ByteBuffer in = little(data);
        in.position(10); // total bytes (4), tail offset (4), element count (2)
        List<Bytes> result = new ArrayList<>();
        while (true) {
            int previous = in.get() & 0xFF;
            if (previous == 0xFF) {
                return result;
            }
            if (previous == 0xFE) {
                in.getInt();
            }
            int head = in.get() & 0xFF;
            result.add(switch (head >> 6) {
                case 0 -> text(in, head & 0x3F);
                case 1 -> text(in, (head & 0x3F) << 8 | in.get() & 0xFF);
                case 2 -> text(in, Integer.reverseBytes(in.getInt())); // the one big-endian field
                default -> switch (head) {
                    case 0xC0 -> number(in.getShort());
                    case 0xD0 -> number(in.getInt());
                    case 0xE0 -> number(in.getLong());
                    case 0xF0 -> number(int24(in));
                    case 0xFE -> number(in.get());
                    default -> {
                        if (head < 0xF1 || head > 0xFD) {
                            throw new IOException("bad ziplist entry " + head);
                        }
                        yield number((head & 0x0F) - 1); // 0 to 12 stored in the header itself
                    }
                };
            });
        }
    }

    /** LZF, the small compressor Redis uses for strings longer than 20 bytes. */
    static byte[] lzf(byte[] in, int size) throws IOException {
        byte[] out = new byte[size];
        int from = 0;
        int to = 0;
        while (from < in.length) {
            int control = in[from++] & 0xFF;
            if (control < 32) {
                int length = control + 1;
                System.arraycopy(in, from, out, to, length);
                from += length;
                to += length;
                continue;
            }
            int length = control >> 5;
            if (length == 7) {
                length += in[from++] & 0xFF;
            }
            int source = to - ((control & 0x1F) << 8) - (in[from++] & 0xFF) - 1;
            if (source < 0) {
                throw new IOException("bad LZF reference");
            }
            // Byte by byte on purpose: the source may overlap what is being written.
            for (int i = 0; i < length + 2; i++) {
                out[to++] = out[source++];
            }
        }
        if (to != size) {
            throw new IOException("LZF data has the wrong size");
        }
        return out;
    }

    static double score(Bytes text) throws IOException {
        String value = new String(text.data, StandardCharsets.US_ASCII);
        return switch (value) {
            case "inf" -> Double.POSITIVE_INFINITY;
            case "-inf" -> Double.NEGATIVE_INFINITY;
            default -> {
                try {
                    yield Double.parseDouble(value);
                } catch (NumberFormatException e) {
                    throw new IOException("bad score " + value);
                }
            }
        };
    }
}
