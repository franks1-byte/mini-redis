package miniredis;

import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.ThreadLocalRandom;

/** Commands that work on keys of any type. */
final class KeyCommands {
    private KeyCommands() {
    }

    static void register() {
        Commands.add("DEL", -2, KeyCommands::delete);
        Commands.add("UNLINK", -2, KeyCommands::delete);
        Commands.add("EXISTS", -2, c -> {
            int found = 0;
            for (int i = 1; i < c.count(); i++) {
                found += c.db().get(c.bytes(i)) != null ? 1 : 0;
            }
            c.reply.integer(found);
        });
        Commands.add("TYPE", 2, c -> c.reply.simple(typeOf(c.db().get(c.bytes(1)))));
        Commands.add("KEYS", 2, c -> c.reply.bulks(
                c.db().keys().stream().filter(k -> Glob.matches(c.args[1], k.data)).toList()));
        Commands.add("RANDOMKEY", 1, c -> {
            List<Bytes> keys = c.db().keys();
            c.reply.bulk(keys.isEmpty() ? null : keys.get(ThreadLocalRandom.current().nextInt(keys.size())));
        });
        Commands.add("SCAN", -2, KeyCommands::scan);
        Commands.add("RENAME", 3, c -> rename(c, true));
        Commands.add("RENAMENX", 3, c -> rename(c, false));

        Commands.add("EXPIRE", -3, c -> expire(c, 1000, true));
        Commands.add("PEXPIRE", -3, c -> expire(c, 1, true));
        Commands.add("EXPIREAT", -3, c -> expire(c, 1000, false));
        Commands.add("PEXPIREAT", -3, c -> expire(c, 1, false));
        Commands.add("TTL", 2, c -> c.reply.integer(ttl(c, 1000)));
        Commands.add("PTTL", 2, c -> c.reply.integer(ttl(c, 1)));
        Commands.add("PERSIST", 2, c -> {
            boolean done = c.db().get(c.bytes(1)) != null && c.db().persist(c.bytes(1));
            if (done) {
                c.db().changed(c.bytes(1));
            }
            c.reply.integer(done ? 1 : 0);
        });
    }

    static String typeOf(Object value) {
        return switch (value) {
            case null -> "none";
            case Bytes b -> "string";
            case ListValue l -> "list";
            case SetValue s -> "set";
            case HashValue h -> "hash";
            case SortedSet z -> "zset";
            default -> throw new IllegalStateException();
        };
    }

    private static void delete(Call c) {
        int removed = 0;
        for (int i = 1; i < c.count(); i++) {
            Bytes key = c.bytes(i);
            removed += c.db().get(key) != null && c.db().delete(key) ? 1 : 0;
        }
        c.reply.integer(removed);
    }

    /**
     * The cursor is a hash value: each call returns the keys with the next smallest hashes. A key that
     * exists for the whole scan has one fixed hash, so it is always returned, even while others change.
     */
    private static void scan(Call c) {
        long cursor;
        try {
            cursor = Long.parseUnsignedLong(c.text(1));
        } catch (NumberFormatException e) {
            throw new CommandException("ERR invalid cursor");
        }
        byte[] pattern = null;
        String type = null;
        long count = 10;
        for (int i = 2; i < c.count(); i += 2) {
            if (i + 1 >= c.count()) {
                throw CommandException.syntax();
            }
            switch (c.option(i)) {
                case "MATCH" -> pattern = c.args[i + 1];
                case "TYPE" -> type = c.text(i + 1).toLowerCase();
                case "COUNT" -> {
                    count = c.integer(i + 1);
                    if (count < 1) {
                        throw CommandException.syntax();
                    }
                }
                default -> throw CommandException.syntax();
            }
        }
        List<Bytes> keys = c.db().keys();
        // Keep the `count` smallest hashes at or above the cursor, then add any key that ties with them.
        PriorityQueue<Long> smallest = new PriorityQueue<>((a, b) -> Long.compare(b, a));
        for (Bytes key : keys) {
            long hash = slot(key);
            if (hash >= cursor) {
                smallest.add(hash);
                if (smallest.size() > count) {
                    smallest.poll();
                }
            }
        }
        long limit = smallest.isEmpty() ? -1 : smallest.peek();
        boolean more = false;
        List<Bytes> page = new ArrayList<>();
        for (Bytes key : keys) {
            long hash = slot(key);
            if (hash > limit && limit >= 0) {
                more = true;
            } else if (hash >= cursor && hash <= limit && (pattern == null || Glob.matches(pattern, key.data))
                    && (type == null || type.equals(typeOf(c.db().get(key))))) {
                page.add(key);
            }
        }
        c.reply.array(2);
        c.reply.bulk(Long.toString(more ? limit + 1 : 0));
        c.reply.bulks(page);
    }

    private static long slot(Bytes key) {
        return Integer.toUnsignedLong(key.hashCode() * 0x9E3779B1);
    }

    private static void rename(Call c, boolean replace) {
        Database db = c.db();
        Bytes from = c.bytes(1);
        Bytes to = c.bytes(2);
        Object value = db.get(from);
        if (value == null) {
            throw new CommandException("ERR no such key");
        }
        if (!replace && db.get(to) != null) {
            c.reply.integer(0);
            return;
        }
        if (!from.equals(to)) {
            long expiry = db.expiry(from);
            db.delete(from);
            db.delete(to);
            db.put(to, value);
            if (expiry >= 0) {
                db.expireAt(to, expiry);
            }
        }
        if (replace) {
            c.reply.ok();
        } else {
            c.reply.integer(1);
        }
    }

    private static void expire(Call c, long unit, boolean relative) {
        long amount = c.integer(2);
        boolean nx = false;
        boolean xx = false;
        boolean gt = false;
        boolean lt = false;
        for (int i = 3; i < c.count(); i++) {
            switch (c.option(i)) {
                case "NX" -> nx = true;
                case "XX" -> xx = true;
                case "GT" -> gt = true;
                case "LT" -> lt = true;
                default -> throw new CommandException("ERR Unsupported option " + c.text(i));
            }
        }
        if (nx && (xx || gt || lt)) {
            throw new CommandException("ERR NX and XX, GT or LT options at the same time are not compatible");
        }
        if (gt && lt) {
            throw new CommandException("ERR GT and LT options at the same time are not compatible");
        }
        long when = deadline(c, amount, unit, relative);
        Bytes key = c.bytes(1);
        if (c.db().get(key) == null) {
            c.reply.integer(0);
            return;
        }
        long now = c.db().expiry(key);
        // A key without an expiry counts as living forever.
        if ((nx && now >= 0) || (xx && now < 0) || (gt && (now < 0 || when <= now)) || (lt && now >= 0 && when >= now)) {
            c.reply.integer(0);
            return;
        }
        if (when <= System.currentTimeMillis()) {
            c.db().delete(key);
        } else {
            c.db().expireAt(key, when);
        }
        c.reply.integer(1);
    }

    static long deadline(Call c, long amount, long unit, boolean relative) {
        try {
            long millis = Math.multiplyExact(amount, unit);
            return relative ? Math.addExact(millis, System.currentTimeMillis()) : millis;
        } catch (ArithmeticException e) {
            throw new CommandException("ERR invalid expire time in '" + c.text(0).toLowerCase() + "' command");
        }
    }

    private static long ttl(Call c, long unit) {
        Bytes key = c.bytes(1);
        if (c.db().get(key) == null) {
            return -2;
        }
        long at = c.db().expiry(key);
        return at < 0 ? -1 : (Math.max(0, at - System.currentTimeMillis()) + unit / 2) / unit;
    }
}
