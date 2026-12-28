package miniredis;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/** Sets. */
final class SetCommands {
    private SetCommands() {
    }

    private enum Combine { INTERSECT, UNION, DIFFERENCE }

    static void register() {
        Commands.add("SADD", -3, c -> {
            SetValue set = set(c, 1);
            SetValue target = set == null ? new SetValue() : set;
            int added = 0;
            for (int i = 2; i < c.count(); i++) {
                added += target.add(c.bytes(i)) ? 1 : 0;
            }
            if (added > 0) {
                c.db().put(c.bytes(1), target);
            }
            c.reply.integer(added);
        });
        Commands.add("SREM", -3, c -> {
            SetValue set = set(c, 1);
            int removed = 0;
            for (int i = 2; set != null && i < c.count(); i++) {
                removed += set.remove(c.bytes(i)) ? 1 : 0;
            }
            afterRemoval(c, set, removed);
            c.reply.integer(removed);
        });
        Commands.add("SCARD", 2, c -> c.reply.integer(orEmpty(c, 1).size()));
        Commands.add("SISMEMBER", 3, c -> c.reply.integer(orEmpty(c, 1).contains(c.bytes(2)) ? 1 : 0));
        Commands.add("SMEMBERS", 2, c -> c.reply.bulks(orEmpty(c, 1)));
        Commands.add("SPOP", -2, c -> random(c, true));
        Commands.add("SRANDMEMBER", -2, c -> random(c, false));
        Commands.add("SINTER", -2, c -> c.reply.bulks(combine(c, 1, Combine.INTERSECT)));
        Commands.add("SUNION", -2, c -> c.reply.bulks(combine(c, 1, Combine.UNION)));
        Commands.add("SDIFF", -2, c -> c.reply.bulks(combine(c, 1, Combine.DIFFERENCE)));
        Commands.add("SINTERSTORE", -3, c -> store(c, Combine.INTERSECT));
        Commands.add("SUNIONSTORE", -3, c -> store(c, Combine.UNION));
        Commands.add("SDIFFSTORE", -3, c -> store(c, Combine.DIFFERENCE));
    }

    private static SetValue set(Call c, int i) {
        return c.db().get(c.bytes(i), SetValue.class);
    }

    private static SetValue orEmpty(Call c, int i) {
        SetValue set = set(c, i);
        return set == null ? new SetValue() : set;
    }

    private static void afterRemoval(Call c, SetValue set, int removed) {
        if (removed > 0 && set.isEmpty()) {
            c.db().delete(c.bytes(1));
        } else if (removed > 0) {
            c.db().changed(c.bytes(1));
        }
    }

    private static SetValue combine(Call c, int firstKey, Combine how) {
        List<SetValue> others = new ArrayList<>();
        for (int i = firstKey; i < c.count(); i++) {
            others.add(orEmpty(c, i)); // read them all first, so a wrong type fails before any work
        }
        SetValue result = new SetValue();
        result.addAll(others.get(0));
        for (SetValue other : others.subList(1, others.size())) {
            switch (how) {
                case INTERSECT -> result.retainAll(other);
                case UNION -> result.addAll(other);
                case DIFFERENCE -> other.forEach(result::remove);
            }
        }
        return result;
    }

    private static void store(Call c, Combine how) {
        SetValue result = combine(c, 2, how);
        c.db().delete(c.bytes(1));
        if (!result.isEmpty()) {
            c.db().put(c.bytes(1), result);
        }
        c.reply.integer(result.size());
    }

    private static void random(Call c, boolean remove) {
        if (c.count() > 3) {
            throw CommandException.syntax();
        }
        boolean many = c.count() == 3;
        long count = many ? c.integer(2) : 1;
        if (remove && count < 0) {
            throw new CommandException("ERR value is out of range, must be positive");
        }
        SetValue set = set(c, 1);
        List<Bytes> members = new ArrayList<>(set == null ? List.of() : set);
        List<Bytes> picked = new ArrayList<>();
        if (count < 0) {
            if (count < -1_000_000) {
                throw new CommandException("ERR value is out of range");
            }
            // A negative count may return the same member more than once.
            for (long i = 0; i < -count && !members.isEmpty(); i++) {
                picked.add(members.get(ThreadLocalRandom.current().nextInt(members.size())));
            }
        } else {
            Collections.shuffle(members, ThreadLocalRandom.current());
            picked = members.subList(0, (int) Math.min(count, members.size()));
        }
        if (remove && set != null) {
            picked.forEach(set::remove);
            afterRemoval(c, set, picked.size());
        }
        if (many) {
            c.reply.bulks(picked);
        } else {
            c.reply.bulk(picked.isEmpty() ? null : picked.get(0));
        }
    }
}
