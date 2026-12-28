package miniredis;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;

/**
 * Unit tests, then the tests that matter most: the same commands sent to this server and to the real
 * redis-server, with every reply compared. Those are skipped when redis-server is not installed.
 */
public final class AllTests {
    private interface Test {
        void run() throws Exception;
    }

    private static int failed;

    private static void test(String name, Test body) {
        try {
            body.run();
            System.out.println("ok    " + name);
        } catch (Exception | AssertionError e) {
            failed++;
            System.out.println("FAIL  " + name);
            e.printStackTrace(System.out);
        }
    }

    public static void main(String[] args) throws Exception {
        test("parser accepts commands split at every byte", AllTests::parserSplits);
        test("parser rejects bad input", AllTests::parserErrors);
        test("skip list agrees with a TreeSet", AllTests::skipList);
        test("list ring buffer agrees with ArrayList", AllTests::ring);
        test("glob patterns", AllTests::globs);
        test("number formatting", AllTests::numbers);
        test("keys expire", AllTests::expiry);
        test("WATCH stops a transaction when a key changes", AllTests::watch);
        test("publish and subscribe", AllTests::pubsub);
        test("SCAN returns every key that stays", AllTests::scan);
        test("large pipeline and large values", AllTests::pipeline);
        test("damaged dump files are rejected", AllTests::damagedDump);
        if (hasRedis()) {
            test("fixed commands: same replies as real Redis", AllTests::fixedCommands);
            test("random commands: same replies as real Redis", AllTests::randomCommands);
            test("loads a dump written by real Redis", AllTests::loadsRealDump);
            test("real Redis loads a dump written here", AllTests::realLoadsOurDump);
        } else {
            System.out.println("skip  comparison with real Redis (redis-server is not on the PATH)");
        }
        System.out.println(failed == 0 ? "All tests passed" : failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    // Running servers

    private static final class Mini implements AutoCloseable {
        final Server server;
        final Thread thread;

        Mini(Path dump) throws IOException {
            server = new Server("127.0.0.1", 0, dump);
            thread = new Thread(() -> {
                try {
                    server.run();
                } catch (IOException e) {
                    e.printStackTrace();
                }
            });
            thread.start();
        }

        @Override
        public void close() throws Exception {
            server.stop();
            thread.join();
            server.close();
        }
    }

    private static final class Real implements AutoCloseable {
        final Process process;
        final int port;

        Real(Path folder, String... extra) throws Exception {
            try (ServerSocket free = new ServerSocket(0)) {
                port = free.getLocalPort();
            }
            List<String> command = new ArrayList<>(List.of("redis-server", "--port", "" + port, "--save", "",
                    "--dir", folder.toString(), "--bind", "127.0.0.1"));
            command.addAll(List.of(extra));
            process = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(folder.resolve("redis.log").toFile()).start();
            for (int i = 0; ; i++) {
                try (RespClient client = new RespClient(port)) {
                    if (client.call("PING").equals("PONG")) {
                        return;
                    }
                } catch (IOException e) {
                    if (i > 100 || !process.isAlive()) {
                        throw new IOException("redis-server did not start: "
                                + Files.readString(folder.resolve("redis.log")));
                    }
                }
                Thread.sleep(50);
            }
        }

        @Override
        public void close() throws Exception {
            process.destroy();
            process.waitFor();
        }
    }

    private static boolean hasRedis() {
        try {
            return new ProcessBuilder("redis-server", "--version").start().waitFor() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    // Unit tests

    private static void parserSplits() throws Exception {
        byte[] stream = concat(RespClient.encode("SET", "k", "a\r\nb"), "PING\r\n".getBytes(),
                RespClient.encode("GET", ""), "SET x \"two words\"\r\n".getBytes());
        for (int step = 1; step <= stream.length; step++) {
            RequestParser parser = new RequestParser();
            List<String> seen = new ArrayList<>();
            for (int at = 0; at < stream.length; at += step) {
                parser.feed(ByteBuffer.wrap(stream, at, Math.min(step, stream.length - at)));
                for (byte[][] next = parser.next(); next != null; next = parser.next()) {
                    seen.add(String.join("|", Arrays.stream(next).map(String::new).toList()));
                }
            }
            Check.equal(List.of("SET|k|a\r\nb", "PING", "GET|", "SET|x|two words"), seen, "step " + step);
        }
    }

    private static void parserErrors() {
        for (String bad : List.of("*1\r\n+OK\r\n", "*x\r\n", "*1\r\n$-5\r\n", "*99999999\r\n", "GET \"open\r\n")) {
            RequestParser parser = new RequestParser();
            parser.feed(ByteBuffer.wrap(bad.getBytes()));
            try {
                parser.next();
                throw new AssertionError("accepted " + bad);
            } catch (RequestParser.ProtocolException expected) {
                // good
            }
        }
    }

    private record Item(double score, String member) implements Comparable<Item> {
        @Override
        public int compareTo(Item o) {
            return score != o.score ? Double.compare(score, o.score) : member.compareTo(o.member);
        }
    }

    private static void skipList() {
        Random random = new Random(1);
        SortedSet set = new SortedSet();
        TreeSet<Item> model = new TreeSet<>();
        for (int step = 0; step < 20_000; step++) {
            String member = "m" + random.nextInt(300);
            Double old = set.score(Bytes.of(member));
            if (old != null) {
                model.remove(new Item(old, member));
            }
            if (random.nextInt(3) == 0) {
                Check.equal(old != null, set.remove(Bytes.of(member)), "remove");
            } else {
                double score = random.nextInt(50);
                set.put(Bytes.of(member), score);
                model.add(new Item(score, member));
            }
            if (step % 200 == 0) {
                List<Item> all = new ArrayList<>(model);
                Check.equal(all.size(), set.size(), "size");
                SortedSet.Node back = set.last();
                for (int i = 0; i < all.size(); i++) {
                    Bytes name = Bytes.of(all.get(i).member);
                    Check.equal(i, set.rank(name), "rank");
                    Check.equal(name, set.at(i).member, "at");
                    Check.equal(all.get(all.size() - 1 - i).member, back.member.toString(), "backwards");
                    back = back.previous();
                }
            }
        }
    }

    private static void ring() {
        Random random = new Random(2);
        ListValue list = new ListValue();
        List<Bytes> model = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            Bytes value = Bytes.of("v" + i);
            switch (model.isEmpty() ? random.nextInt(2) : random.nextInt(4)) {
                case 0 -> {
                    list.pushFirst(value);
                    model.add(0, value);
                }
                case 1 -> {
                    list.pushLast(value);
                    model.add(value);
                }
                case 2 -> Check.equal(model.remove(0), list.popFirst(), "popFirst");
                default -> Check.equal(model.remove(model.size() - 1), list.popLast(), "popLast");
            }
        }
        List<Bytes> copy = new ArrayList<>();
        list.forEach(copy::add);
        Check.equal(model, copy, "content");
    }

    private static void globs() {
        String[][] cases = {{"h?llo", "hello", "y"}, {"h?llo", "hllo", "n"}, {"h*o", "hello", "y"},
            {"*a*b", "xaxxb", "y"}, {"*a*b", "xaxxbc", "n"}, {"h[ae]llo", "hallo", "y"}, {"h[^e]llo", "hello", "n"},
            {"h[a-c]llo", "hbllo", "y"}, {"a\\*b", "a*b", "y"}, {"a\\*b", "axb", "n"}, {"", "", "y"}, {"*", "", "y"},
            {"user:*:name", "user:1:2:name", "y"}};
        for (String[] c : cases) {
            Check.equal(c[2].equals("y"), Glob.matches(c[0].getBytes(), c[1].getBytes()), c[0] + " ~ " + c[1]);
        }
    }

    private static void numbers() {
        Check.equal("3", Numbers.format(3.0), "whole");
        Check.equal("0.1", Numbers.format(0.1), "tenth");
        Check.equal("-1.5", Numbers.format(-1.5), "negative");
        Check.equal("1e+21", Numbers.format(1e21), "large");
        Check.equal("inf", Numbers.format(Double.POSITIVE_INFINITY), "infinite");
        for (String bad : List.of("", " 1", "+1", "01", "1.0", "9223372036854775808", "-0")) {
            Check.equal(null, Numbers.toLong(bad.getBytes()), "'" + bad + "'");
        }
        for (String bad : List.of("", "nan", "1d", "0x1p3", " 1")) {
            Check.equal(null, Numbers.toDouble(bad.getBytes()), "'" + bad + "'");
        }
    }

    // Behaviour over a socket

    private static void expiry() throws Exception {
        try (Mini mini = new Mini(null); RespClient c = new RespClient(mini.server.port())) {
            c.call("SET", "a", "1", "PX", "80");
            c.call("SET", "b", "1", "PX", "80");
            c.call("SET", "stay", "1");
            Check.equal("\"1\"", c.call("GET", "a"), "before");
            Thread.sleep(120);
            Check.equal("(nil)", c.call("GET", "a"), "after");
            Check.equal("-2", c.call("TTL", "a"), "ttl of a missing key");
            Thread.sleep(1200);
            Check.equal("1", c.call("DBSIZE"), "the sweep removes keys nobody reads");
        }
    }

    private static void watch() throws Exception {
        try (Mini mini = new Mini(null); RespClient a = new RespClient(mini.server.port());
                RespClient b = new RespClient(mini.server.port())) {
            a.call("SET", "stock", "5");
            a.call("WATCH", "stock");
            b.call("DECR", "stock");
            a.call("MULTI");
            a.call("SET", "stock", "99");
            Check.equal("(nil array)", a.call("EXEC"), "exec after a change");
            Check.equal("\"4\"", a.call("GET", "stock"), "value");
            a.call("WATCH", "stock");
            a.call("MULTI");
            a.call("INCR", "stock");
            Check.equal("[5]", a.call("EXEC"), "exec without a change");
        }
    }

    private static void pubsub() throws Exception {
        try (Mini mini = new Mini(null); RespClient sub = new RespClient(mini.server.port());
                RespClient pub = new RespClient(mini.server.port())) {
            Check.equal("[\"subscribe\", \"news\", 1]", sub.call("SUBSCRIBE", "news"), "subscribe");
            Check.equal("[\"psubscribe\", \"n*\", 2]", sub.call("PSUBSCRIBE", "n*"), "psubscribe");
            Check.equal("2", pub.call("PUBLISH", "news", "hi"), "receivers");
            Check.equal("[\"message\", \"news\", \"hi\"]", sub.read(), "message");
            Check.equal("[\"pmessage\", \"n*\", \"news\", \"hi\"]", sub.read(), "pmessage");
            Check.that(sub.call("GET", "x").startsWith("(error)"), "GET is refused while subscribed");
        }
    }

    private static void scan() throws Exception {
        try (Mini mini = new Mini(null); RespClient c = new RespClient(mini.server.port())) {
            for (int i = 0; i < 500; i++) {
                c.call("SET", "stay:" + i, "1");
            }
            TreeSet<String> seen = new TreeSet<>();
            String cursor = "0";
            int extra = 0;
            do {
                c.call("SET", "new:" + extra++, "1"); // keys that arrive during the scan
                String reply = c.call("SCAN", cursor, "COUNT", "20", "MATCH", "stay:*");
                cursor = reply.substring(2, reply.indexOf('"', 2));
                for (String part : reply.split("\"")) {
                    if (part.startsWith("stay:")) {
                        Check.that(seen.add(part), "returned twice: " + part);
                    }
                }
            } while (!cursor.equals("0"));
            Check.equal(500, seen.size(), "keys seen");
        }
    }

    private static void pipeline() throws Exception {
        try (Mini mini = new Mini(null); RespClient c = new RespClient(mini.server.port())) {
            String big = "x".repeat(5_000_000);
            Check.equal("OK", c.call("SET", "big", big), "set 5 MB");
            Check.equal('"' + big + '"', c.call("GET", "big"), "get 5 MB");
            byte[][] parts = new byte[10_000][];
            Arrays.fill(parts, RespClient.encode("INCR", "n"));
            c.send(concat(parts));
            for (int i = 1; i <= parts.length; i++) {
                Check.equal("" + i, c.read(), "pipelined reply");
            }
        }
    }

    private static void damagedDump() throws Exception {
        Path folder = Files.createTempDirectory("mini-redis");
        Path dump = folder.resolve("dump.rdb");
        try (Mini mini = new Mini(dump); RespClient c = new RespClient(mini.server.port())) {
            c.call("RPUSH", "list", "a", "b", "c");
            Check.equal("OK", c.call("SAVE"), "save");
        }
        byte[] good = Files.readAllBytes(dump);
        for (int i = 0; i < good.length; i++) {
            byte[] bad = good.clone();
            bad[i] ^= 0x15;
            rejects(bad, "flipped byte " + i);
            rejects(Arrays.copyOf(good, i), "cut at " + i);
        }
    }

    private static void rejects(byte[] data, String what) {
        try {
            miniredis.rdb.RdbReader.read(data, new Keyspace(null));
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("accepted a damaged file: " + what);
    }

    // Comparison with the real server

    private static void fixedCommands() throws Exception {
        String script = """
                PING|PING hi|ECHO x|SET a 1|GET a|GET|SET a 1 2|SET a 1 EX|SET a 1 EX 0|SET a 1 EX x|SET a 2 NX
                SET b 2 XX|SET a 3 GET|SET a 5 NX GET|GETSET a 9|GETDEL a|GETDEL a|MSET a 1 b|MSET a 1 b 2|MGET a zz b
                INCR a|INCRBY a 10|DECRBY a 3|SET s abc|INCR s|INCRBYFLOAT a 0.5|INCRBYFLOAT a 0.1|INCR a
                SET big 9223372036854775807|INCR big|DECRBY big -9223372036854775808|APPEND s def|STRLEN s
                GETRANGE s 0 -1|GETRANGE s -3 -1|GETRANGE s 2 1|GETRANGE s 0 100|GETRANGE s -100 2|GETRANGE s -1 -5
                GETRANGE s 0 -100|GETRANGE s 50 60|SETRANGE s 3 XYZ|SETRANGE s 10 !|GET s|SETRANGE s -1 x|SETRANGE none 5 q
                TYPE s|TYPE nothing|EXISTS s s nothing|LPUSH s 1|HSET s a 1|SADD s 1|ZADD s 1 a|DEL s nothing
                RPUSH l a b c d e|LPUSH l z y|LRANGE l 0 -1|LRANGE l -3 -2|LRANGE l 5 1|LRANGE l 0 100|LINDEX l 0
                LINDEX l -1|LINDEX l 99|LSET l 0 Q|LSET l 99 Q|LSET no 0 Q|LREM l 1 a|LLEN l|LTRIM l 1 3|LRANGE l 0 -1
                LPOP l|RPOP l 2|LPOP l|LPOP l 2|LPOP l -1|EXISTS l|LPUSHX l 1|RPUSH l 1 2 3|RPOPLPUSH l l|LMOVE l m LEFT LEFT
                LRANGE l 0 -1|LMOVE l m UP LEFT|LRANGE x a b|RPOPLPUSH none m
                HSET h a 1 b 2|HSET h a 1 b|HSET h a 9 c 3|HGET h a|HGET h zz|HMGET h a zz b|HGETALL h|HKEYS h|HVALS h|HLEN h
                HEXISTS h a|HDEL h a zz|HINCRBY h b 5|HINCRBY h c x|HSET h t text|HINCRBY h t 1|HSETNX h b 1|HSETNX h new 1
                HDEL h b c t new|EXISTS h|HGETALL h
                SADD st c a b a|SCARD st|SISMEMBER st a|SISMEMBER st q|SREM st a q|SADD st2 b x|SINTERSTORE d st st2|SMEMBERS d
                SDIFFSTORE d st st2|SMEMBERS d|SUNIONSTORE d st st2|SCARD d|SINTERSTORE d st none|EXISTS d|SPOP none|SPOP none 2
                ZADD z 1 a 2 b 3 c|ZADD z 1 a 2|ZADD z x a|ZADD z NX 9 a|ZADD z XX CH 9 a 1 new|ZADD z GT 5 a|ZADD z LT CH 5 a
                ZADD z INCR 1.5 a|ZADD z NX INCR 1 a|ZADD z NX XX 1 a|ZADD z GT LT 1 a|ZSCORE z a|ZSCORE z q|ZRANK z a|ZREVRANK z a
                ZRANK z q|ZINCRBY z 2 b|ZCARD z|ZRANGE z 0 -1 WITHSCORES|ZRANGE z 0 1 REV|ZREVRANGE z 0 -1|ZRANGEBYSCORE z 3 +inf
                ZRANGEBYSCORE z (3 6 WITHSCORES|ZRANGEBYSCORE z -inf +inf LIMIT 1 1|ZREVRANGEBYSCORE z +inf -inf LIMIT 0 2
                ZRANGE z (3 inf BYSCORE|ZRANGE z inf (3 BYSCORE REV LIMIT 0 1|ZRANGE z 0 1 LIMIT 0 1|ZRANGE z a b|ZCOUNT z 3 5
                ZCOUNT z (3 (4|ZCOUNT z a b|ZRANGEBYSCORE z 1 2 REV|ZADD z inf i|ZADD z INCR -inf i|ZREM z a b c i|EXISTS z
                SET t 1|TTL t|TTL none|EXPIRE t 100|TTL t|EXPIRE t 50 GT|EXPIRE t 50 LT|EXPIRE t 50 NX|EXPIRE t 9 NX XX|EXPIRE t 9 GT LT
                EXPIRE t 1 BAD|PERSIST t|PERSIST t|EXPIRE t 10 XX|EXPIRE t -1|EXISTS t|EXPIRE none 5|SET t 1 EX 100|SET t 2 KEEPTTL|TTL t
                SET t 3|TTL t|SETEX t 0 x|SETEX t 10 x|PSETEX t 10000 x|TTL t|EXPIRE t 9223372036854775807|INCR t
                RENAME t t2|RENAME none x|TTL t2|RENAMENX t2 a|RENAME t2 a|GET a|MSETNX a 1 q 2|MSETNX q1 1 q2 2|SELECT 1|DBSIZE|SELECT 99
                SELECT x|SELECT 0
                MULTI|SET m1 1|INCR m1|LPUSH m1 x|GET m1|EXEC|MULTI|MULTI|NOPE|EXEC|MULTI|GET|EXEC|EXEC|DISCARD|MULTI|DISCARD
                WATCH a|MULTI|WATCH b|EXEC|UNWATCH|NOPE a b|PUBLISH c m|CLIENT GETNAME|CLIENT SETNAME me|CLIENT GETNAME""";
        Path folder = Files.createTempDirectory("mini-redis");
        try (Mini mini = new Mini(null); Real real = new Real(folder);
                RespClient a = new RespClient(mini.server.port()); RespClient b = new RespClient(real.port)) {
            int count = 0;
            for (String command : script.split("[|\n]")) {
                String[] words = command.trim().split(" ");
                Check.equal(b.call(words), a.call(words), "reply to: " + command);
                count++;
            }
            System.out.println("      " + count + " commands compared");
        }
    }

    private static void randomCommands() throws Exception {
        Path folder = Files.createTempDirectory("mini-redis");
        try (Mini mini = new Mini(null); Real real = new Real(folder);
                RespClient a = new RespClient(mini.server.port()); RespClient b = new RespClient(real.port)) {
            Random random = new Random(42);
            int total = 40_000;
            for (int i = 0; i < total; i++) {
                String[] command = randomCommand(random);
                String expected = b.call(command);
                String actual = a.call(command);
                if (List.of("SMEMBERS", "SINTER", "SUNION", "SDIFF", "HGETALL", "HKEYS", "HVALS", "KEYS")
                        .contains(command[0])) {
                    expected = sorted(expected); // Redis gives no order for these
                    actual = sorted(actual);
                }
                Check.equal(expected, actual, "command " + i + ": " + String.join(" ", command));
            }
            System.out.println("      " + total + " commands compared");
        }
    }

    private static String sorted(String reply) {
        if (!reply.startsWith("[")) {
            return reply;
        }
        String[] parts = reply.substring(1, reply.length() - 1).split(", ");
        Arrays.sort(parts);
        return String.join(", ", parts);
    }

    private static String[] randomCommand(Random r) {
        String key = "k" + r.nextInt(12);
        String other = "k" + r.nextInt(12);
        String member = "m" + r.nextInt(8);
        String n = "" + (r.nextInt(12) - 6);
        String m = "" + (r.nextInt(12) - 6);
        String score = "" + (r.nextInt(21) - 10) + (r.nextBoolean() ? "" : ".5");
        String high = "" + r.nextInt(10);
        String side = r.nextBoolean() ? "LEFT" : "RIGHT";
        String line = switch (r.nextInt(52)) {
            case 0 -> "SET k v" + n;
            case 1 -> "SET k " + n;
            case 2 -> "GET k";
            case 3 -> "INCRBY k " + n;
            case 4 -> "APPEND k " + member;
            case 5 -> "GETRANGE k " + n + " " + m;
            case 6 -> "SETRANGE k " + high + " " + member;
            case 7 -> "DEL k";
            case 8 -> "TYPE k";
            case 9 -> "RENAME k o";
            case 10 -> "EXISTS k o";
            case 11, 12 -> "RPUSH k " + member + " " + n;
            case 13, 14 -> "LPUSH k " + member + " " + m;
            case 15 -> "LPOP k";
            case 16 -> "RPOP k " + high;
            case 17 -> "LRANGE k " + n + " " + m;
            case 18 -> "LTRIM k " + n + " " + m;
            case 19 -> "LREM k " + n + " " + member;
            case 20 -> "LINDEX k " + n;
            case 21 -> "LSET k " + n + " " + member;
            case 22 -> "LMOVE k o " + side + " RIGHT";
            case 23, 24 -> "HSET k " + member + " " + n;
            case 25 -> "HGETALL k";
            case 26 -> "HDEL k " + member;
            case 27 -> "HINCRBY k " + member + " " + n;
            case 28 -> "HMGET k " + member + " " + n;
            case 29, 30 -> "SADD k " + member + " " + n;
            case 31 -> "SREM k " + member;
            case 32 -> "SMEMBERS k";
            case 33 -> "SINTER k o";
            case 34 -> "SUNION k o";
            case 35 -> "SDIFF k o";
            case 36 -> "SUNIONSTORE k o " + key;
            case 37, 38, 39 -> "ZADD k " + score + " " + member + " " + m + " " + n;
            case 40 -> "ZREM k " + member;
            case 41 -> "ZRANGE k " + n + " " + m + " WITHSCORES";
            case 42 -> "ZREVRANGE k " + n + " " + m;
            case 43 -> "ZRANGEBYSCORE k (" + n + " " + high + " WITHSCORES";
            case 44 -> "ZREVRANGEBYSCORE k " + high + " " + n + " LIMIT 1 2";
            case 45 -> "ZCOUNT k " + n + " (" + high;
            case 46 -> "ZRANK k " + member;
            case 47 -> "ZREVRANK k " + member;
            case 48 -> "ZINCRBY k " + score + " " + member;
            case 49 -> "KEYS k[0-" + high + "]";
            case 50 -> "SETNX k " + n;
            default -> "STRLEN k";
        };
        String[] words = line.split(" ");
        for (int i = 1; i < words.length; i++) {
            words[i] = words[i].equals("k") ? key : words[i].equals("o") ? other : words[i];
        }
        return words;
    }

    private static final String[][] SNAPSHOT = {{"GET", "text"}, {"GET", "number"}, {"GET", "long"}, {"GET", "binary"},
        {"LRANGE", "list", "0", "-1"}, {"LRANGE", "biglist", "0", "-1"}, {"SMEMBERS", "ints"}, {"SMEMBERS", "words"},
        {"SMEMBERS", "bigset"}, {"HGETALL", "hash"}, {"HGETALL", "bighash"}, {"ZRANGE", "scores", "0", "-1", "WITHSCORES"},
        {"ZRANGE", "bigscores", "0", "-1", "WITHSCORES"}, {"TYPE", "gone"}, {"DBSIZE"}};

    /** One key for every way Redis stores data: small ones are packed, big ones are not. */
    private static void fill(RespClient c) throws IOException {
        String repeated = "compress me ".repeat(200);
        c.call("SET", "text", "hello");
        c.call("SET", "number", "-12345678");
        c.call("SET", "long", repeated);
        c.call("SET", "binary", "\0\u00ff\r\n\u0080");
        String[] values = {"0", "12", "13", "-1", "127", "-129", "4095", "-4096", "4096", "32768", "-8388608", "8388607",
            "2147483648", "-9223372036854775808", "word", "", "y".repeat(63), "y".repeat(64), "y".repeat(5000)};
        for (String value : values) {
            c.call("RPUSH", "list", value);
            c.call("HSET", "hash", "f" + value.length() + value.substring(0, Math.min(9, value.length())), value);
        }
        c.call("SADD", "ints", "1", "-70000", "5000000000");
        c.call("SADD", "words", "a", "b", "c");
        c.call("ZADD", "scores", "1", "a", "2.5", "b", "-inf", "low", "inf", "high", "0.1", "tenth");
        for (int i = 0; i < 700; i++) {
            c.call("RPUSH", "biglist", "item " + i + " " + "z".repeat(i % 90));
            c.call("SADD", "bigset", "member " + i);
            c.call("HSET", "bighash", "field " + i, "value " + i * 7919);
            c.call("ZADD", "bigscores", "" + i / 8.0, "m" + i);
        }
        c.call("SET", "ttl", "1", "EX", "5000");
        c.call("SET", "gone", "1", "PX", "1");
        c.call("SELECT", "3");
        c.call("SET", "other db", "yes");
        c.call("SELECT", "0");
        try {
            Thread.sleep(20);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        c.call("GET", "gone");
    }

    private static List<String> snapshot(RespClient c) throws IOException {
        List<String> all = new ArrayList<>();
        for (String[] command : SNAPSHOT) {
            String reply = c.call(command);
            // Older Redis prints 0.1 as 0.10000000000000001. Same number, different text.
            reply = reply.replace("0.10000000000000001", "0.1");
            all.add(command[0].equals("SMEMBERS") || command[0].equals("HGETALL") ? sorted(reply) : reply);
        }
        long ttl = Long.parseLong(c.call("TTL", "ttl"));
        Check.that(ttl > 4900 && ttl <= 5000, "ttl is " + ttl);
        c.call("SELECT", "3");
        all.add(c.call("GET", "other db"));
        c.call("SELECT", "0");
        return all;
    }

    private static void loadsRealDump() throws Exception {
        for (String compression : List.of("yes", "no")) {
            Path folder = Files.createTempDirectory("mini-redis");
            List<String> expected;
            try (Real real = new Real(folder, "--rdbcompression", compression);
                    RespClient c = new RespClient(real.port)) {
                fill(c);
                Check.equal("OK", c.call("SAVE"), "save");
                expected = snapshot(c);
            }
            try (Mini mini = new Mini(folder.resolve("dump.rdb")); RespClient c = new RespClient(mini.server.port())) {
                Check.equal(expected, snapshot(c), "data after loading");
            }
        }
    }

    private static void realLoadsOurDump() throws Exception {
        Path folder = Files.createTempDirectory("mini-redis");
        List<String> expected;
        try (Mini mini = new Mini(folder.resolve("dump.rdb")); RespClient c = new RespClient(mini.server.port())) {
            fill(c);
            Check.equal("OK", c.call("SAVE"), "save");
            expected = snapshot(c);
        }
        try (Real real = new Real(folder); RespClient c = new RespClient(real.port)) {
            Check.equal(expected, snapshot(c), "data after loading");
        }
    }

    private static byte[] concat(byte[]... parts) {
        ByteBuffer all = ByteBuffer.allocate(Arrays.stream(parts).mapToInt(p -> p.length).sum());
        for (byte[] part : parts) {
            all.put(part);
        }
        return all.array();
    }

    static {
        // Keep the console readable on Windows, where the default is not UTF-8.
        System.setOut(new java.io.PrintStream(System.out, true, StandardCharsets.UTF_8));
    }
}
