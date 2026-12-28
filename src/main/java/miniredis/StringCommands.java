package miniredis;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Arrays;

/** GET, SET and everything else on plain values. */
final class StringCommands {
    private static final int MAX_LENGTH = 512 * 1024 * 1024;

    private StringCommands() {
    }

    static void register() {
        Commands.add("GET", 2, c -> c.reply.bulk(string(c, 1)));
        Commands.add("SET", -3, StringCommands::set);
        Commands.add("SETNX", 3, c -> {
            boolean free = c.db().get(c.bytes(1)) == null;
            if (free) {
                c.db().put(c.bytes(1), c.bytes(2));
            }
            c.reply.integer(free ? 1 : 0);
        });
        Commands.add("SETEX", 4, c -> setWithExpiry(c, 1000));
        Commands.add("PSETEX", 4, c -> setWithExpiry(c, 1));
        Commands.add("GETSET", 3, c -> {
            Bytes old = string(c, 1);
            replace(c, c.bytes(1), c.bytes(2));
            c.reply.bulk(old);
        });
        Commands.add("GETDEL", 2, c -> {
            Bytes old = string(c, 1);
            c.db().delete(c.bytes(1));
            c.reply.bulk(old);
        });
        Commands.add("MGET", -2, c -> {
            c.reply.array(c.count() - 1);
            for (int i = 1; i < c.count(); i++) {
                c.reply.bulk(c.db().get(c.bytes(i)) instanceof Bytes value ? value : null);
            }
        });
        Commands.add("MSET", -3, c -> {
            setMany(c);
            c.reply.ok();
        });
        Commands.add("MSETNX", -3, c -> {
            boolean free = true;
            for (int i = 1; i < c.count(); i += 2) {
                free &= c.db().get(c.bytes(i)) == null;
            }
            if (free || c.count() % 2 == 0) {
                setMany(c);
            }
            c.reply.integer(free ? 1 : 0);
        });
        Commands.add("STRLEN", 2, c -> {
            Bytes value = string(c, 1);
            c.reply.integer(value == null ? 0 : value.data.length);
        });
        Commands.add("APPEND", 3, c -> {
            Bytes old = string(c, 1);
            byte[] head = old == null ? new byte[0] : old.data;
            byte[] joined = Arrays.copyOf(head, checkLength((long) head.length + c.args[2].length));
            System.arraycopy(c.args[2], 0, joined, head.length, c.args[2].length);
            c.db().put(c.bytes(1), new Bytes(joined));
            c.reply.integer(joined.length);
        });
        Commands.add("GETRANGE", 4, StringCommands::getRange);
        Commands.add("SETRANGE", 4, StringCommands::setRange);
        Commands.add("INCR", 2, c -> increment(c, 1));
        Commands.add("DECR", 2, c -> increment(c, -1));
        Commands.add("INCRBY", 3, c -> increment(c, c.integer(2)));
        Commands.add("DECRBY", 3, c -> {
            if (c.integer(2) == Long.MIN_VALUE) {
                throw new CommandException("ERR decrement would overflow");
            }
            increment(c, -c.integer(2));
        });
        Commands.add("INCRBYFLOAT", 3, StringCommands::incrementFloat);
    }

    private static Bytes string(Call c, int i) {
        return c.db().get(c.bytes(i), Bytes.class);
    }

    /** SET semantics: overwrites any type and removes the expiry. */
    private static void replace(Call c, Bytes key, Bytes value) {
        c.db().persist(key);
        c.db().put(key, value);
    }

    private static void set(Call c) {
        boolean nx = false;
        boolean xx = false;
        boolean keep = false;
        boolean get = false;
        long expireAt = -1;
        for (int i = 3; i < c.count(); i++) {
            String option = c.option(i);
            switch (option) {
                case "NX" -> nx = true;
                case "XX" -> xx = true;
                case "GET" -> get = true;
                case "KEEPTTL" -> keep = true;
                case "EX", "PX", "EXAT", "PXAT" -> {
                    if (expireAt >= 0 || ++i >= c.count()) {
                        throw CommandException.syntax();
                    }
                    long amount = c.integer(i);
                    if (amount <= 0) {
                        throw new CommandException("ERR invalid expire time in 'set' command");
                    }
                    expireAt = KeyCommands.deadline(c, amount, option.startsWith("EX") ? 1000 : 1, !option.endsWith("AT"));
                }
                default -> throw CommandException.syntax();
            }
        }
        if ((nx && xx) || (keep && expireAt >= 0)) {
            throw CommandException.syntax();
        }
        Bytes key = c.bytes(1);
        Object old = c.db().get(key);
        if (get && old != null && !(old instanceof Bytes)) {
            throw CommandException.wrongType();
        }
        boolean write = !(nx && old != null) && !(xx && old == null);
        if (write) {
            if (!keep) {
                c.db().persist(key);
            }
            c.db().put(key, c.bytes(2));
            if (expireAt >= 0) {
                c.db().expireAt(key, expireAt);
            }
        }
        if (get) {
            c.reply.bulk((Bytes) old);
        } else if (write) {
            c.reply.ok();
        } else {
            c.reply.nil();
        }
    }

    private static void setWithExpiry(Call c, long unit) {
        long amount = c.integer(2);
        if (amount <= 0) {
            throw new CommandException("ERR invalid expire time in '" + c.text(0).toLowerCase() + "' command");
        }
        long when = KeyCommands.deadline(c, amount, unit, true);
        c.db().put(c.bytes(1), c.bytes(3));
        c.db().expireAt(c.bytes(1), when);
        c.reply.ok();
    }

    private static void setMany(Call c) {
        if (c.count() % 2 == 0) {
            throw c.wrongArity();
        }
        for (int i = 1; i < c.count(); i += 2) {
            replace(c, c.bytes(i), c.bytes(i + 1));
        }
    }

    private static void getRange(Call c) {
        long start = c.integer(2);
        long stop = c.integer(3);
        Bytes value = string(c, 1);
        byte[] data = value == null ? new byte[0] : value.data;
        if (start < 0 && stop < 0 && start > stop) {
            c.reply.bulk(new byte[0]);
            return;
        }
        // Unlike LRANGE, a stop before the first byte still means the first byte.
        int[] range = Call.range(start, stop < 0 ? Math.max(0, stop + data.length) : stop, data.length);
        c.reply.bulk(Arrays.copyOfRange(data, range[0], range[1]));
    }

    private static void setRange(Call c) {
        long offset = c.integer(2);
        if (offset < 0) {
            throw new CommandException("ERR offset is out of range");
        }
        Bytes old = string(c, 1);
        byte[] data = old == null ? new byte[0] : old.data;
        byte[] patch = c.args[3];
        if (patch.length > 0) {
            int size = checkLength(offset > MAX_LENGTH ? offset : offset + patch.length);
            data = Arrays.copyOf(data, Math.max(data.length, size));
            System.arraycopy(patch, 0, data, (int) offset, patch.length);
            c.db().put(c.bytes(1), new Bytes(data));
        }
        c.reply.integer(data.length);
    }

    private static int checkLength(long length) {
        if (length > MAX_LENGTH) {
            throw new CommandException("ERR string exceeds maximum allowed size (proto-max-bulk-len)");
        }
        return (int) length;
    }

    private static void increment(Call c, long by) {
        Bytes old = string(c, 1);
        Long value = old == null ? Long.valueOf(0) : Numbers.toLong(old.data);
        if (value == null) {
            throw CommandException.notInteger();
        }
        long result;
        try {
            result = Math.addExact(value, by);
        } catch (ArithmeticException e) {
            throw new CommandException("ERR increment or decrement would overflow");
        }
        c.db().put(c.bytes(1), Bytes.of(Long.toString(result)));
        c.reply.integer(result);
    }

    private static void incrementFloat(Call c) {
        Bytes old = string(c, 1);
        Double value = old == null ? Double.valueOf(0) : Numbers.toDouble(old.data);
        Double by = Numbers.toDouble(c.args[2]);
        if (value == null || by == null) {
            throw new CommandException("ERR value is not a valid float");
        }
        if (Double.isInfinite(value) || Double.isInfinite(by)) {
            throw new CommandException("ERR increment would produce NaN or Infinity");
        }
        // Decimal arithmetic, so 0.1 + 0.2 is 0.3. Redis gets the same from C's long double.
        BigDecimal sum = (old == null ? BigDecimal.ZERO : new BigDecimal(old.toString()))
                .add(new BigDecimal(c.text(2)));
        String text = sum.signum() == 0 ? "0"
                : sum.round(new MathContext(17)).stripTrailingZeros().toPlainString();
        c.db().put(c.bytes(1), Bytes.of(text));
        c.reply.bulk(text);
    }
}
