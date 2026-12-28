package miniredis;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import miniredis.rdb.RdbReader;
import miniredis.rdb.RdbWriter;

/** All state shared by the connections: 16 databases, pub/sub subscriptions, and the dump file. */
public final class Keyspace {
    public static final int DATABASES = 16;

    private final Database[] databases = new Database[DATABASES];
    final Map<Bytes, Set<Session>> channels = new HashMap<>();
    final Map<Bytes, Set<Session>> patterns = new HashMap<>();
    final Set<Session> sessions = new HashSet<>();
    final Path dump;
    final long startedAt = System.currentTimeMillis();
    long lastSave = System.currentTimeMillis() / 1000;
    long commandsRun;
    volatile boolean stopping;
    private CompletableFuture<Void> saving = CompletableFuture.completedFuture(null);

    public Keyspace(Path dump) {
        this.dump = dump;
        for (int i = 0; i < DATABASES; i++) {
            databases[i] = new Database();
        }
    }

    public Database database(int index) {
        return databases[index];
    }

    public void load() throws IOException {
        if (dump != null && Files.exists(dump)) {
            RdbReader.read(Files.readAllBytes(dump), this);
        }
    }

    public void save() throws IOException {
        if (saving()) {
            throw new CommandException("ERR Background save already in progress");
        }
        write(RdbWriter.write(this));
        lastSave = System.currentTimeMillis() / 1000;
    }

    /**
     * Real Redis forks, so the child sees a frozen copy of memory. The JVM cannot fork, so the snapshot is
     * encoded on the server thread and only the disk write happens in the background.
     */
    void saveInBackground() {
        if (saving()) {
            throw new CommandException("ERR Background save already in progress");
        }
        byte[] snapshot = RdbWriter.write(this);
        saving = CompletableFuture.runAsync(() -> {
            try {
                write(snapshot);
            } catch (IOException e) {
                System.err.println("Background save failed: " + e.getMessage());
            }
        });
        lastSave = System.currentTimeMillis() / 1000;
    }

    boolean saving() {
        return !saving.isDone();
    }

    void waitForSave() {
        saving.join();
    }

    private void write(byte[] data) throws IOException {
        if (dump == null) {
            throw new CommandException("ERR no dump file is configured");
        }
        // Write beside the old file and swap, so a crash cannot destroy the last good dump.
        Path temp = dump.resolveSibling(dump.getFileName() + ".tmp");
        Files.write(temp, data);
        Files.move(temp, dump, StandardCopyOption.REPLACE_EXISTING);
    }

    void sweep() {
        for (Database database : databases) {
            database.sweep();
        }
    }

    // Pub/sub

    int publish(Bytes channel, Bytes message) {
        int receivers = 0;
        for (Session session : channels.getOrDefault(channel, Set.of())) {
            session.reply.array(3);
            session.reply.bulk("message");
            session.reply.bulk(channel);
            session.reply.bulk(message);
            session.wake();
            receivers++;
        }
        for (Map.Entry<Bytes, Set<Session>> entry : patterns.entrySet()) {
            if (!Glob.matches(entry.getKey().data, channel.data)) {
                continue;
            }
            for (Session session : entry.getValue()) {
                session.reply.array(4);
                session.reply.bulk("pmessage");
                session.reply.bulk(entry.getKey());
                session.reply.bulk(channel);
                session.reply.bulk(message);
                session.wake();
                receivers++;
            }
        }
        return receivers;
    }

    static void join(Map<Bytes, Set<Session>> topics, Bytes name, Session session) {
        topics.computeIfAbsent(name, k -> new LinkedHashSet<>()).add(session);
    }

    static void leave(Map<Bytes, Set<Session>> topics, Bytes name, Session session) {
        topics.computeIfPresent(name, (k, set) -> set.remove(session) && set.isEmpty() ? null : set);
    }

    public void open(Session session) {
        sessions.add(session);
    }

    public void close(Session session) {
        sessions.remove(session);
        session.unwatchAll();
        session.channels.forEach(name -> leave(channels, name, session));
        session.patterns.forEach(name -> leave(patterns, name, session));
    }
}
