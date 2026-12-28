package miniredis.rdb;

/** CRC-64 with the "Jones" polynomial, the checksum at the end of every RDB file. */
final class Crc64 {
    private static final long[] TABLE = new long[256];

    static {
        for (int i = 0; i < 256; i++) {
            long crc = i;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 1) != 0 ? (crc >>> 1) ^ 0x95AC9329AC4BC9B5L : crc >>> 1;
            }
            TABLE[i] = crc;
        }
    }

    private Crc64() {
    }

    static long of(byte[] data, int length) {
        long crc = 0;
        for (int i = 0; i < length; i++) {
            crc = TABLE[(int) (crc ^ data[i]) & 0xFF] ^ (crc >>> 8);
        }
        return crc;
    }
}
