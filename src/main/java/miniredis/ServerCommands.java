package miniredis;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Connection, transaction, pub/sub and admin commands. */
final class ServerCommands {
    private ServerCommands() {
    }

    static void register() {
        Commands.add("PING", -1, ServerCommands::ping);
        Commands.add("ECHO", 2, c -> c.reply.bulk(c.args[1]));
        Commands.add("QUIT", -1, c -> {
            c.reply.ok();
            c.session.closing = true;
        });
        Commands.add("SELECT", 2, c -> {
            Long index = Numbers.toLong(c.args[1]);
            if (index == null) {
                throw CommandException.notInteger();
            }
            if (index < 0 || index >= Keyspace.DATABASES) {
                throw new CommandException("ERR DB index is out of range");
            }
            c.session.database = index.intValue();
            c.reply.ok();
        });
        Commands.add("HELLO", -1, ServerCommands::hello);
        Commands.add("CLIENT", -2, ServerCommands::client);
        // redis-cli asks for command docs when it starts. An empty list is a valid answer.
        Commands.add("COMMAND", -1, c -> c.reply.array(0));
        Commands.add("CONFIG", -2, ServerCommands::config);
        Commands.add("INFO", -1, ServerCommands::info);

        Commands.add("DBSIZE", 1, c -> c.reply.integer(c.db().size()));
        Commands.add("FLUSHDB", -1, c -> {
            c.db().clear();
            c.reply.ok();
        });
        Commands.add("FLUSHALL", -1, c -> {
            for (int i = 0; i < Keyspace.DATABASES; i++) {
                c.keyspace.database(i).clear();
            }
            c.reply.ok();
        });
        Commands.add("SAVE", 1, c -> {
            save(c);
            c.reply.ok();
        });
        Commands.add("BGSAVE", -1, c -> {
            c.keyspace.saveInBackground();
            c.reply.simple("Background saving started");
        });
        Commands.add("LASTSAVE", 1, c -> c.reply.integer(c.keyspace.lastSave));
        Commands.add("SHUTDOWN", -1, c -> {
            c.keyspace.waitForSave();
            if (c.keyspace.dump != null && !(c.count() > 1 && c.option(1).equals("NOSAVE"))) {
                save(c);
            }
            c.keyspace.stopping = true;
        });

        Commands.add("MULTI", 1, c -> {
            if (c.session.inTransaction) {
                throw new CommandException("ERR MULTI calls can not be nested");
            }
            c.session.inTransaction = true;
            c.reply.ok();
        });
        Commands.add("EXEC", 1, ServerCommands::exec);
        Commands.add("DISCARD", 1, c -> {
            if (!c.session.inTransaction) {
                throw new CommandException("ERR DISCARD without MULTI");
            }
            c.session.endTransaction();
            c.reply.ok();
        });
        Commands.add("WATCH", -2, c -> {
            if (c.session.inTransaction) {
                throw new CommandException("ERR WATCH inside MULTI is not allowed");
            }
            for (int i = 1; i < c.count(); i++) {
                c.db().get(c.bytes(i)); // drops the key first if it has already expired
                c.session.watch(c.db(), c.bytes(i));
            }
            c.reply.ok();
        });
        Commands.add("UNWATCH", 1, c -> {
            c.session.unwatchAll();
            c.reply.ok();
        });

        Commands.add("PUBLISH", 3, c -> c.reply.integer(c.keyspace.publish(c.bytes(1), c.bytes(2))));
        Commands.add("SUBSCRIBE", -2,
                c -> subscribe(c, "subscribe", c.session.channels, c.keyspace.channels));
        Commands.add("PSUBSCRIBE", -2,
                c -> subscribe(c, "psubscribe", c.session.patterns, c.keyspace.patterns));
        Commands.add("UNSUBSCRIBE", -1,
                c -> unsubscribe(c, "unsubscribe", c.session.channels, c.keyspace.channels));
        Commands.add("PUNSUBSCRIBE", -1,
                c -> unsubscribe(c, "punsubscribe", c.session.patterns, c.keyspace.patterns));
    }

    private static void ping(Call c) {
        if (c.count() > 2) {
            throw c.wrongArity();
        }
        if (c.session.subscriptions() > 0) {
            c.reply.array(2);
            c.reply.bulk("pong");
            c.reply.bulk(c.count() == 2 ? c.args[1] : new byte[0]);
        } else if (c.count() == 2) {
            c.reply.bulk(c.args[1]);
        } else {
            c.reply.simple("PONG");
        }
    }

    private static void hello(Call c) {
        if (c.count() > 1 && !c.text(1).equals("2")) {
            throw new CommandException("NOPROTO unsupported protocol version");
        }
        c.reply.array(6);
        c.reply.bulk("server");
        c.reply.bulk("mini-redis");
        c.reply.bulk("proto");
        c.reply.integer(2);
        c.reply.bulk("mode");
        c.reply.bulk("standalone");
    }

    private static void client(Call c) {
        switch (c.option(1)) {
            case "SETNAME" -> {
                if (c.count() != 3) {
                    throw c.wrongArity();
                }
                c.session.name = c.text(2);
                c.reply.ok();
            }
            case "GETNAME" -> c.reply.bulk(c.session.name.isEmpty() ? null : Bytes.of(c.session.name));
            case "SETINFO" -> c.reply.ok();
            default -> throw new CommandException("ERR unknown subcommand '" + c.text(1) + "'");
        }
    }

    private static void config(Call c) {
        if (!c.option(1).equals("GET") || c.count() < 3) {
            throw new CommandException("ERR only CONFIG GET is supported");
        }
        Map<String, String> settings = Map.of("databases", String.valueOf(Keyspace.DATABASES), "appendonly", "no",
                "save", "", "dbfilename", c.keyspace.dump == null ? "" : c.keyspace.dump.getFileName().toString());
        List<Map.Entry<String, String>> hits = new ArrayList<>();
        for (Map.Entry<String, String> entry : settings.entrySet()) {
            for (int i = 2; i < c.count(); i++) {
                if (Glob.matches(c.args[i], Bytes.of(entry.getKey()).data)) {
                    hits.add(entry);
                    break;
                }
            }
        }
        c.reply.array(hits.size() * 2);
        for (Map.Entry<String, String> entry : hits) {
            c.reply.bulk(entry.getKey());
            c.reply.bulk(entry.getValue());
        }
    }

    private static void info(Call c) {
        Runtime runtime = Runtime.getRuntime();
        StringBuilder text = new StringBuilder();
        text.append("# Server\r\nserver_name:mini-redis\r\n");
        text.append("java_version:").append(System.getProperty("java.version")).append("\r\n");
        text.append("uptime_in_seconds:")
                .append((System.currentTimeMillis() - c.keyspace.startedAt) / 1000).append("\r\n");
        text.append("\r\n# Clients\r\nconnected_clients:").append(c.keyspace.sessions.size()).append("\r\n");
        text.append("\r\n# Memory\r\nused_memory:").append(runtime.totalMemory() - runtime.freeMemory()).append("\r\n");
        text.append("\r\n# Stats\r\ntotal_commands_processed:").append(c.keyspace.commandsRun).append("\r\n");
        text.append("\r\n# Keyspace\r\n");
        for (int i = 0; i < Keyspace.DATABASES; i++) {
            Database db = c.keyspace.database(i);
            if (db.size() > 0) {
                text.append("db").append(i).append(":keys=").append(db.size())
                        .append(",expires=").append(db.expiring()).append("\r\n");
            }
        }
        c.reply.bulk(text.toString());
    }

    private static void save(Call c) {
        try {
            c.keyspace.save();
        } catch (IOException e) {
            throw new CommandException("ERR could not write the dump file: " + e.getMessage());
        }
    }

    private static void exec(Call c) {
        Session session = c.session;
        if (!session.inTransaction) {
            throw new CommandException("ERR EXEC without MULTI");
        }
        boolean broken = session.transactionBroken;
        boolean spoiled = session.spoiled();
        List<byte[][]> queued = List.copyOf(session.queued);
        session.endTransaction();
        if (broken) {
            throw new CommandException("EXECABORT Transaction discarded because of previous errors.");
        }
        if (spoiled) {
            c.reply.nilArray();
            return;
        }
        // One thread runs everything, so nothing can slip in between these commands.
        c.reply.array(queued.size());
        queued.forEach(args -> Commands.runQueued(c, args));
    }

    private static void subscribe(Call c, String kind, Set<Bytes> mine, Map<Bytes, Set<Session>> topics) {
        for (int i = 1; i < c.count(); i++) {
            Bytes name = c.bytes(i);
            mine.add(name);
            Keyspace.join(topics, name, c.session);
            confirm(c, kind, name);
        }
    }

    private static void unsubscribe(Call c, String kind, Set<Bytes> mine, Map<Bytes, Set<Session>> topics) {
        List<Bytes> names = new ArrayList<>();
        for (int i = 1; i < c.count(); i++) {
            names.add(c.bytes(i));
        }
        if (names.isEmpty()) {
            names.addAll(mine);
        }
        if (names.isEmpty()) {
            confirm(c, kind, null);
        }
        for (Bytes name : names) {
            mine.remove(name);
            Keyspace.leave(topics, name, c.session);
            confirm(c, kind, name);
        }
    }

    private static void confirm(Call c, String kind, Bytes name) {
        c.reply.array(3);
        c.reply.bulk(kind);
        c.reply.bulk(name);
        c.reply.integer(c.session.subscriptions());
    }
}
