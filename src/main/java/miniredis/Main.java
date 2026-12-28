package miniredis;

import java.io.IOException;
import java.nio.file.Path;

public final class Main {
    private static final String USAGE = """
            Usage: java -jar mini-redis.jar [--port 6379] [--host 127.0.0.1] [--dump dump.rdb]

            The server loads the dump file when it starts. SAVE, BGSAVE and SHUTDOWN write it.
            There is no password, so keep the host on 127.0.0.1 unless the network is private.""";

    private Main() {
    }

    public static void main(String[] args) {
        String host = "127.0.0.1";
        int port = 6379;
        Path dump = Path.of("dump.rdb");
        try {
            for (int i = 0; i < args.length; i += 2) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException(args[i]);
                }
                switch (args[i]) {
                    case "--host" -> host = args[i + 1];
                    case "--port" -> port = Integer.parseInt(args[i + 1]);
                    case "--dump" -> dump = Path.of(args[i + 1]);
                    default -> throw new IllegalArgumentException(args[i]);
                }
            }
        } catch (IllegalArgumentException e) {
            System.err.println(USAGE);
            System.exit(2);
        }
        try (Server server = new Server(host, port, dump.toAbsolutePath())) {
            System.out.println("mini-redis is listening on " + host + ":" + server.port());
            server.run();
        } catch (IOException e) {
            System.err.println("mini-redis: " + e.getMessage());
            System.exit(1);
        }
    }
}
