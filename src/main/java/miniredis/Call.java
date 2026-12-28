package miniredis;

import java.nio.charset.StandardCharsets;

/** One command being run: its arguments, who sent it, and where the answer goes. */
final class Call {
    final Keyspace keyspace;
    final Session session;
    final byte[][] args;
    final Reply reply;

    Call(Keyspace keyspace, Session session, byte[][] args) {
        this.keyspace = keyspace;
        this.session = session;
        this.args = args;
        this.reply = session.reply;
    }

    Database db() {
        return keyspace.database(session.database);
    }

    int count() {
        return args.length;
    }

    Bytes bytes(int i) {
        return new Bytes(args[i]);
    }

    String text(int i) {
        return new String(args[i], StandardCharsets.UTF_8);
    }

    /** An option name in upper case, such as EX or WITHSCORES. */
    String option(int i) {
        return text(i).toUpperCase();
    }

    long integer(int i) {
        Long value = Numbers.toLong(args[i]);
        if (value == null) {
            throw CommandException.notInteger();
        }
        return value;
    }

    double decimal(int i) {
        Double value = Numbers.toDouble(args[i]);
        if (value == null) {
            throw new CommandException("ERR value is not a valid float");
        }
        return value;
    }

    CommandException wrongArity() {
        return new CommandException("ERR wrong number of arguments for '" + text(0).toLowerCase() + "' command");
    }

    /**
     * Turns Redis start/stop positions, where -1 is the last item, into a [from, to) range.
     */
    static int[] range(long start, long stop, int size) {
        long from = start < 0 ? Math.max(0, start + size) : start;
        long to = stop < 0 ? stop + size : Math.min(stop, size - 1L);
        return from > to || from >= size ? new int[] {0, 0} : new int[] {(int) from, (int) to + 1};
    }
}
