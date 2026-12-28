package miniredis;

/** Lists. */
final class ListCommands {
    private ListCommands() {
    }

    static void register() {
        Commands.add("LPUSH", -3, c -> push(c, true, true));
        Commands.add("RPUSH", -3, c -> push(c, false, true));
        Commands.add("LPUSHX", -3, c -> push(c, true, false));
        Commands.add("RPUSHX", -3, c -> push(c, false, false));
        Commands.add("LPOP", -2, c -> pop(c, true));
        Commands.add("RPOP", -2, c -> pop(c, false));
        Commands.add("LLEN", 2, c -> {
            ListValue list = list(c, 1);
            c.reply.integer(list == null ? 0 : list.size());
        });
        Commands.add("LRANGE", 4, c -> {
            long start = c.integer(2);
            long stop = c.integer(3);
            ListValue list = list(c, 1);
            int[] range = Call.range(start, stop, list == null ? 0 : list.size());
            c.reply.array(range[1] - range[0]);
            for (int i = range[0]; i < range[1]; i++) {
                c.reply.bulk(list.get(i));
            }
        });
        Commands.add("LINDEX", 3, c -> {
            ListValue list = list(c, 1);
            long index = c.integer(2);
            index += list != null && index < 0 ? list.size() : 0;
            c.reply.bulk(list == null || index < 0 || index >= list.size() ? null : list.get((int) index));
        });
        Commands.add("LSET", 4, ListCommands::set);
        Commands.add("LREM", 4, ListCommands::remove);
        Commands.add("LTRIM", 4, c -> {
            long start = c.integer(2);
            long stop = c.integer(3);
            ListValue list = list(c, 1);
            if (list != null) {
                int[] range = Call.range(start, stop, list.size());
                ListValue kept = new ListValue();
                for (int i = range[0]; i < range[1]; i++) {
                    kept.pushLast(list.get(i));
                }
                store(c, c.bytes(1), kept);
            }
            c.reply.ok();
        });
        Commands.add("RPOPLPUSH", 3, c -> move(c, false, true));
        Commands.add("LMOVE", 5, c -> move(c, isLeft(c, 3), isLeft(c, 4)));
    }

    private static ListValue list(Call c, int i) {
        return c.db().get(c.bytes(i), ListValue.class);
    }

    /** Empty lists do not exist in Redis: the key goes away with the last item. */
    private static void store(Call c, Bytes key, ListValue list) {
        if (list.size() == 0) {
            c.db().delete(key);
        } else {
            c.db().put(key, list);
        }
    }

    private static void push(Call c, boolean left, boolean create) {
        ListValue list = list(c, 1);
        if (list == null) {
            if (!create) {
                c.reply.integer(0);
                return;
            }
            list = new ListValue();
        }
        for (int i = 2; i < c.count(); i++) {
            if (left) {
                list.pushFirst(c.bytes(i));
            } else {
                list.pushLast(c.bytes(i));
            }
        }
        c.db().put(c.bytes(1), list);
        c.reply.integer(list.size());
    }

    private static void pop(Call c, boolean left) {
        if (c.count() > 3) {
            throw c.wrongArity();
        }
        boolean many = c.count() == 3;
        Long count = many ? Numbers.toLong(c.args[2]) : Long.valueOf(1);
        if (count == null || count < 0) {
            throw new CommandException("ERR value is out of range, must be positive");
        }
        ListValue list = list(c, 1);
        if (list == null) {
            if (many) {
                c.reply.nilArray();
            } else {
                c.reply.nil();
            }
            return;
        }
        int take = (int) Math.min(count, list.size());
        if (many) {
            c.reply.array(take);
        }
        for (int i = 0; i < take; i++) {
            c.reply.bulk(left ? list.popFirst() : list.popLast());
        }
        if (take > 0) {
            store(c, c.bytes(1), list);
        }
    }

    private static void set(Call c) {
        ListValue list = list(c, 1);
        if (list == null) {
            throw new CommandException("ERR no such key");
        }
        long index = c.integer(2);
        index += index < 0 ? list.size() : 0;
        if (index < 0 || index >= list.size()) {
            throw new CommandException("ERR index out of range");
        }
        list.set((int) index, c.bytes(3));
        c.db().changed(c.bytes(1));
        c.reply.ok();
    }

    private static void remove(Call c) {
        long count = c.integer(2);
        ListValue list = list(c, 1);
        if (list == null) {
            c.reply.integer(0);
            return;
        }
        Bytes target = c.bytes(3);
        long limit = count == 0 ? Long.MAX_VALUE : Math.abs(count);
        boolean fromEnd = count < 0;
        ListValue kept = new ListValue();
        int removed = 0;
        for (int i = 0; i < list.size(); i++) {
            Bytes value = list.get(fromEnd ? list.size() - 1 - i : i);
            if (removed < limit && value.equals(target)) {
                removed++;
            } else if (fromEnd) {
                kept.pushFirst(value);
            } else {
                kept.pushLast(value);
            }
        }
        if (removed > 0) {
            store(c, c.bytes(1), kept);
        }
        c.reply.integer(removed);
    }

    private static boolean isLeft(Call c, int i) {
        return switch (c.option(i)) {
            case "LEFT" -> true;
            case "RIGHT" -> false;
            default -> throw CommandException.syntax();
        };
    }

    private static void move(Call c, boolean fromLeft, boolean toLeft) {
        ListValue source = list(c, 1);
        if (source == null) {
            c.reply.nil();
            return;
        }
        ListValue target = list(c, 2);
        Bytes value = fromLeft ? source.popFirst() : source.popLast();
        if (target == null) {
            target = new ListValue();
        }
        if (toLeft) {
            target.pushFirst(value);
        } else {
            target.pushLast(value);
        }
        if (target != source) {
            store(c, c.bytes(1), source);
        }
        c.db().put(c.bytes(2), target);
        c.reply.bulk(value);
    }
}
