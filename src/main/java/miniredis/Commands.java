package miniredis;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** The command table, and the rules that apply to every command: arity, transactions, subscribe mode. */
public final class Commands {
    interface Handler {
        void run(Call call);
    }

    /** Arity counts the command name. A negative number means "at least this many". */
    private record Entry(int arity, Handler handler) {
    }

    private static final Map<String, Entry> TABLE = new HashMap<>();
    private static final Set<String> NOT_QUEUED = Set.of("EXEC", "DISCARD", "MULTI", "WATCH", "QUIT");
    private static final Set<String> WHILE_SUBSCRIBED =
            Set.of("SUBSCRIBE", "UNSUBSCRIBE", "PSUBSCRIBE", "PUNSUBSCRIBE", "PING", "QUIT");

    static {
        ServerCommands.register();
        KeyCommands.register();
        StringCommands.register();
        ListCommands.register();
        HashCommands.register();
        SetCommands.register();
        SortedSetCommands.register();
    }

    private Commands() {
    }

    static void add(String name, int arity, Handler handler) {
        TABLE.put(name, new Entry(arity, handler));
    }

    static int size() {
        return TABLE.size();
    }

    /** Runs one command. The answer is added to the session's reply buffer. */
    public static void run(Keyspace keyspace, Session session, byte[][] args) {
        Call call = new Call(keyspace, session, args);
        int mark = session.reply.length();
        keyspace.commandsRun++;
        try {
            String name = call.option(0);
            Entry entry = TABLE.get(name);
            if (entry == null) {
                throw unknown(call);
            }
            if (entry.arity > 0 ? args.length != entry.arity : args.length < -entry.arity) {
                throw call.wrongArity();
            }
            if (session.subscriptions() > 0 && !WHILE_SUBSCRIBED.contains(name)) {
                throw new CommandException("ERR Can't execute '" + name.toLowerCase() + "': only (P|S)SUBSCRIBE / "
                        + "(P|S)UNSUBSCRIBE / PING / QUIT / RESET are allowed in this context");
            }
            if (session.inTransaction && !NOT_QUEUED.contains(name)) {
                session.queued.add(args);
                session.reply.simple("QUEUED");
                return;
            }
            entry.handler.run(call);
        } catch (CommandException e) {
            session.reply.truncate(mark);
            session.reply.error(e.getMessage());
            // A command that could not even be queued makes the whole transaction fail at EXEC.
            if (session.inTransaction && !NOT_QUEUED.contains(call.option(0))) {
                session.transactionBroken = true;
            }
        }
    }

    /** Runs a queued command from EXEC. Errors here do not stop the commands after it, same as Redis. */
    static void runQueued(Call parent, byte[][] args) {
        Call call = new Call(parent.keyspace, parent.session, args);
        int mark = call.reply.length();
        try {
            TABLE.get(call.option(0)).handler.run(call);
        } catch (CommandException e) {
            call.reply.truncate(mark);
            call.reply.error(e.getMessage());
        }
    }

    private static CommandException unknown(Call call) {
        StringBuilder rest = new StringBuilder();
        for (int i = 1; i < call.count() && rest.length() < 128; i++) {
            rest.append('\'').append(call.text(i)).append("' ");
        }
        return new CommandException("ERR unknown command '" + call.text(0) + "', with args beginning with: " + rest);
    }
}
