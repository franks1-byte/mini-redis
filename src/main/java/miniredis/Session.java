package miniredis;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** What the server remembers about one connection. */
public class Session {
    record Watched(Database database, Bytes key) {
    }

    int database;
    String name = "";
    boolean closing;

    boolean inTransaction;
    boolean transactionBroken;
    final List<byte[][]> queued = new ArrayList<>();

    private final Set<Watched> watched = new HashSet<>();
    private boolean spoiled;

    final Set<Bytes> channels = new HashSet<>();
    final Set<Bytes> patterns = new HashSet<>();

    public final Reply reply = new Reply();

    void watch(Database database, Bytes key) {
        if (watched.add(new Watched(database, key))) {
            database.watch(key, this);
        }
    }

    void unwatchAll() {
        watched.forEach(w -> w.database().unwatch(w.key(), this));
        watched.clear();
        spoiled = false;
    }

    void spoil() {
        spoiled = true;
    }

    boolean spoiled() {
        return spoiled;
    }

    void endTransaction() {
        inTransaction = false;
        transactionBroken = false;
        queued.clear();
        unwatchAll();
    }

    int subscriptions() {
        return channels.size() + patterns.size();
    }

    /** Called when another session put something in this session's reply buffer. */
    void wake() {
    }
}
