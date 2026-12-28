package miniredis;

import java.util.List;
import java.util.function.BiConsumer;

/** Hashes. */
final class HashCommands {
    private HashCommands() {
    }

    static void register() {
        Commands.add("HSET", -4, c -> c.reply.integer(set(c)));
        Commands.add("HMSET", -4, c -> {
            set(c);
            c.reply.ok();
        });
        Commands.add("HSETNX", 4, c -> {
            HashValue hash = orNew(c);
            boolean added = hash.putIfAbsent(c.bytes(2), c.bytes(3)) == null;
            if (added) {
                c.db().put(c.bytes(1), hash);
            }
            c.reply.integer(added ? 1 : 0);
        });
        Commands.add("HGET", 3, c -> {
            HashValue hash = hash(c);
            c.reply.bulk(hash == null ? null : hash.get(c.bytes(2)));
        });
        Commands.add("HMGET", -3, c -> {
            HashValue hash = hash(c);
            c.reply.array(c.count() - 2);
            for (int i = 2; i < c.count(); i++) {
                c.reply.bulk(hash == null ? null : hash.get(c.bytes(i)));
            }
        });
        Commands.add("HGETALL", 2, c -> each(c, 2, (field, value) -> {
            c.reply.bulk(field);
            c.reply.bulk(value);
        }));
        Commands.add("HKEYS", 2, c -> each(c, 1, (field, value) -> c.reply.bulk(field)));
        Commands.add("HVALS", 2, c -> each(c, 1, (field, value) -> c.reply.bulk(value)));
        Commands.add("HLEN", 2, c -> {
            HashValue hash = hash(c);
            c.reply.integer(hash == null ? 0 : hash.size());
        });
        Commands.add("HEXISTS", 3, c -> {
            HashValue hash = hash(c);
            c.reply.integer(hash != null && hash.containsKey(c.bytes(2)) ? 1 : 0);
        });
        Commands.add("HDEL", -3, HashCommands::delete);
        Commands.add("HINCRBY", 4, HashCommands::increment);
    }

    private static HashValue hash(Call c) {
        return c.db().get(c.bytes(1), HashValue.class);
    }

    private static HashValue orNew(Call c) {
        HashValue hash = hash(c);
        return hash == null ? new HashValue() : hash;
    }

    private static int set(Call c) {
        if (c.count() % 2 != 0) {
            throw c.wrongArity();
        }
        HashValue hash = orNew(c);
        int added = 0;
        for (int i = 2; i < c.count(); i += 2) {
            added += hash.put(c.bytes(i), c.bytes(i + 1)) == null ? 1 : 0;
        }
        c.db().put(c.bytes(1), hash);
        return added;
    }

    private static void each(Call c, int perField, BiConsumer<Bytes, Bytes> write) {
        HashValue hash = hash(c);
        c.reply.array(hash == null ? 0 : hash.size() * perField);
        if (hash != null) {
            hash.forEach(write);
        }
    }

    private static void delete(Call c) {
        HashValue hash = hash(c);
        int removed = 0;
        if (hash != null) {
            for (Bytes field : List.of(c.args).subList(2, c.count()).stream().map(Bytes::new).toList()) {
                removed += hash.remove(field) != null ? 1 : 0;
            }
            if (hash.isEmpty()) {
                c.db().delete(c.bytes(1));
            } else if (removed > 0) {
                c.db().changed(c.bytes(1));
            }
        }
        c.reply.integer(removed);
    }

    private static void increment(Call c) {
        long by = c.integer(3);
        HashValue hash = orNew(c);
        Bytes old = hash.get(c.bytes(2));
        Long value = old == null ? Long.valueOf(0) : Numbers.toLong(old.data);
        if (value == null) {
            throw new CommandException("ERR hash value is not an integer");
        }
        long result;
        try {
            result = Math.addExact(value, by);
        } catch (ArithmeticException e) {
            throw new CommandException("ERR increment or decrement would overflow");
        }
        hash.put(c.bytes(2), Bytes.of(Long.toString(result)));
        c.db().put(c.bytes(1), hash);
        c.reply.integer(result);
    }
}
