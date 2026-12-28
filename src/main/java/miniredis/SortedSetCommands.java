package miniredis;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Sorted sets. */
final class SortedSetCommands {
    private SortedSetCommands() {
    }

    private record Bound(double value, boolean exclusive) {
        static Bound parse(byte[] text) {
            boolean exclusive = text.length > 0 && text[0] == '(';
            Double value = Numbers.toDouble(exclusive ? Arrays.copyOfRange(text, 1, text.length) : text);
            if (value == null) {
                throw new CommandException("ERR min or max is not a float");
            }
            return new Bound(value, exclusive);
        }
    }

    static void register() {
        Commands.add("ZADD", -4, SortedSetCommands::add);
        Commands.add("ZINCRBY", 4, c -> {
            double by = c.decimal(2);
            SortedSet set = orNew(c);
            c.reply.bulk(Numbers.format(increment(c, set, by, c.bytes(3))));
        });
        Commands.add("ZREM", -3, c -> {
            SortedSet set = set(c);
            int removed = 0;
            for (int i = 2; set != null && i < c.count(); i++) {
                removed += set.remove(c.bytes(i)) ? 1 : 0;
            }
            if (removed > 0) {
                if (set.size() == 0) {
                    c.db().delete(c.bytes(1));
                } else {
                    c.db().changed(c.bytes(1));
                }
            }
            c.reply.integer(removed);
        });
        Commands.add("ZCARD", 2, c -> c.reply.integer(orNew(c).size()));
        Commands.add("ZSCORE", 3, c -> {
            Double score = orNew(c).score(c.bytes(2));
            c.reply.bulk(score == null ? null : Bytes.of(Numbers.format(score)));
        });
        Commands.add("ZRANK", 3, c -> rank(c, false));
        Commands.add("ZREVRANK", 3, c -> rank(c, true));
        Commands.add("ZCOUNT", 4, c -> {
            Bound min = Bound.parse(c.args[2]);
            Bound max = Bound.parse(c.args[3]);
            SortedSet set = orNew(c);
            SortedSet.Node first = set.firstFrom(min.value, min.exclusive);
            SortedSet.Node last = set.lastUpTo(max.value, max.exclusive);
            // Two rank lookups instead of walking everything in between.
            c.reply.integer(first == null || last == null ? 0
                    : Math.max(0, set.rank(last.member) - set.rank(first.member) + 1));
        });
        Commands.add("ZRANGE", -4, SortedSetCommands::range);
        Commands.add("ZREVRANGE", -4, c -> byRank(c, true, withScores(c, 4)));
        Commands.add("ZRANGEBYSCORE", -4, c -> byScore(c, false, 4));
        Commands.add("ZREVRANGEBYSCORE", -4, c -> byScore(c, true, 4));
    }

    private static SortedSet set(Call c) {
        return c.db().get(c.bytes(1), SortedSet.class);
    }

    private static SortedSet orNew(Call c) {
        SortedSet set = set(c);
        return set == null ? new SortedSet() : set;
    }

    private static double increment(Call c, SortedSet set, double by, Bytes member) {
        Double old = set.score(member);
        double score = (old == null ? 0 : old) + by;
        if (Double.isNaN(score)) {
            throw new CommandException("ERR resulting score is not a number (NaN)");
        }
        set.put(member, score);
        c.db().put(c.bytes(1), set);
        return score;
    }

    private static void add(Call c) {
        boolean nx = false;
        boolean xx = false;
        boolean gt = false;
        boolean lt = false;
        boolean changedOnly = false;
        boolean increment = false;
        int i = 2;
        options:
        for (; i < c.count(); i++) {
            switch (c.option(i)) {
                case "NX" -> nx = true;
                case "XX" -> xx = true;
                case "GT" -> gt = true;
                case "LT" -> lt = true;
                case "CH" -> changedOnly = true;
                case "INCR" -> increment = true;
                default -> {
                    break options;
                }
            }
        }
        int first = i;
        int pairs = c.count() - first;
        if (pairs == 0 || pairs % 2 != 0) {
            throw CommandException.syntax();
        }
        if (nx && xx) {
            throw new CommandException("ERR XX and NX options at the same time are not compatible");
        }
        if ((gt && lt) || (nx && (gt || lt))) {
            throw new CommandException("ERR GT, LT, and/or NX options at the same time are not compatible");
        }
        if (increment && pairs > 2) {
            throw new CommandException("ERR INCR option supports a single increment-element pair");
        }
        double[] scores = new double[pairs / 2];
        for (int n = 0; n < scores.length; n++) {
            scores[n] = c.decimal(first + n * 2); // check every score before changing anything
        }
        SortedSet set = orNew(c);
        int added = 0;
        int updated = 0;
        Double result = null;
        for (int n = 0; n < scores.length; n++) {
            Bytes member = c.bytes(first + n * 2 + 1);
            Double old = set.score(member);
            if ((old == null && xx) || (old != null && nx)) {
                continue;
            }
            double score = increment && old != null ? old + scores[n] : scores[n];
            if (Double.isNaN(score)) {
                throw new CommandException("ERR resulting score is not a number (NaN)");
            }
            if (old != null && ((gt && score <= old) || (lt && score >= old))) {
                continue;
            }
            set.put(member, score);
            result = score;
            if (old == null) {
                added++;
            } else if (old != score) {
                updated++;
            }
        }
        if (added + updated > 0) {
            c.db().put(c.bytes(1), set);
        }
        if (increment) {
            c.reply.bulk(result == null ? null : Bytes.of(Numbers.format(result)));
        } else {
            c.reply.integer(changedOnly ? added + updated : added);
        }
    }

    private static void rank(Call c, boolean reverse) {
        SortedSet set = orNew(c);
        int rank = set.rank(c.bytes(2));
        if (rank < 0) {
            c.reply.nil();
        } else {
            c.reply.integer(reverse ? set.size() - 1 - rank : rank);
        }
    }

    private static boolean withScores(Call c, int from) {
        for (int i = from; i < c.count(); i++) {
            if (!c.option(i).equals("WITHSCORES")) {
                throw CommandException.syntax();
            }
        }
        return c.count() > from;
    }

    private static void range(Call c) {
        boolean reverse = false;
        boolean byScore = false;
        for (int i = 4; i < c.count(); i++) {
            reverse |= c.option(i).equals("REV");
            byScore |= c.option(i).equals("BYSCORE");
        }
        if (byScore) {
            byScore(c, reverse, 4);
            return;
        }
        boolean scores = false;
        for (int i = 4; i < c.count(); i++) {
            switch (c.option(i)) {
                case "REV" -> { }
                case "WITHSCORES" -> scores = true;
                case "LIMIT" -> throw new CommandException("ERR syntax error, LIMIT is only supported in "
                        + "combination with either BYSCORE or BYLEX");
                default -> throw CommandException.syntax();
            }
        }
        byRank(c, reverse, scores);
    }

    private static void byRank(Call c, boolean reverse, boolean withScores) {
        long start = c.integer(2);
        long stop = c.integer(3);
        SortedSet set = orNew(c);
        int[] range = Call.range(start, stop, set.size());
        int count = range[1] - range[0];
        SortedSet.Node node = count == 0 ? null : set.at(reverse ? set.size() - 1 - range[0] : range[0]);
        c.reply.array(withScores ? count * 2 : count);
        for (int i = 0; i < count; i++) {
            write(c, node, withScores);
            node = reverse ? node.previous() : node.next();
        }
    }

    private static void byScore(Call c, boolean reverse, int optionsFrom) {
        Bound min = Bound.parse(c.args[reverse ? 3 : 2]);
        Bound max = Bound.parse(c.args[reverse ? 2 : 3]);
        boolean withScores = false;
        long skip = 0;
        long limit = -1;
        for (int i = optionsFrom; i < c.count(); i++) {
            switch (c.option(i)) {
                case "WITHSCORES" -> withScores = true;
                case "REV", "BYSCORE" -> {
                    if (!c.option(0).equals("ZRANGE")) {
                        throw CommandException.syntax();
                    }
                }
                case "LIMIT" -> {
                    if (i + 2 >= c.count()) {
                        throw CommandException.syntax();
                    }
                    skip = c.integer(++i);
                    limit = c.integer(++i);
                }
                default -> throw CommandException.syntax();
            }
        }
        SortedSet set = orNew(c);
        List<SortedSet.Node> hits = new ArrayList<>();
        SortedSet.Node node = reverse ? set.lastUpTo(max.value, max.exclusive) : set.firstFrom(min.value, min.exclusive);
        while (node != null && skip >= 0 && (limit < 0 || hits.size() < limit) && inside(node.score, min, max)) {
            if (skip > 0) {
                skip--;
            } else {
                hits.add(node);
            }
            node = reverse ? node.previous() : node.next();
        }
        c.reply.array(withScores ? hits.size() * 2 : hits.size());
        for (SortedSet.Node hit : hits) {
            write(c, hit, withScores);
        }
    }

    private static boolean inside(double score, Bound min, Bound max) {
        return (min.exclusive ? score > min.value : score >= min.value)
                && (max.exclusive ? score < max.value : score <= max.value);
    }

    private static void write(Call c, SortedSet.Node node, boolean withScore) {
        c.reply.bulk(node.member);
        if (withScore) {
            c.reply.bulk(Numbers.format(node.score));
        }
    }
}
