package miniredis;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * The event loop. One thread waits on every socket at once and runs commands one at a time, which is why
 * each command is atomic without any locks.
 */
public final class Server implements AutoCloseable {
    private static final int MAX_PENDING_OUTPUT = 64 * 1024 * 1024;

    private final Keyspace keyspace;
    private final Selector selector;
    private final ServerSocketChannel listener;
    private final ByteBuffer input = ByteBuffer.allocateDirect(64 * 1024);
    private final Set<Connection> dirty = new LinkedHashSet<>();
    private long nextSweep;

    public Server(String host, int port, Path dump) throws IOException {
        keyspace = new Keyspace(dump);
        keyspace.load();
        selector = Selector.open();
        listener = ServerSocketChannel.open();
        listener.setOption(StandardSocketOptions.SO_REUSEADDR, true);
        listener.bind(new InetSocketAddress(host, port), 511);
        listener.configureBlocking(false);
        listener.register(selector, SelectionKey.OP_ACCEPT);
    }

    public int port() {
        return listener.socket().getLocalPort();
    }

    /** One client socket, with the output that did not fit in the kernel's buffer yet. */
    private final class Connection extends Session {
        private final SocketChannel channel;
        private final SelectionKey key;
        private final RequestParser parser = new RequestParser();
        private final Deque<ByteBuffer> pending = new ArrayDeque<>();
        private long pendingBytes;

        Connection(SocketChannel channel) throws IOException {
            this.channel = channel;
            this.key = channel.register(selector, SelectionKey.OP_READ, this);
        }

        @Override
        void wake() {
            dirty.add(this);
        }

        void read() throws IOException {
            input.clear();
            if (channel.read(input) < 0) {
                close();
                return;
            }
            parser.feed(input.flip());
            try {
                byte[][] command;
                while (!closing && !keyspace.stopping && (command = parser.next()) != null) {
                    Commands.run(keyspace, this, command);
                }
            } catch (RequestParser.ProtocolException e) {
                reply.error("ERR Protocol error: " + e.getMessage());
                closing = true;
            }
            dirty.add(this);
        }

        void flush() throws IOException {
            if (!channel.isOpen()) {
                return;
            }
            if (reply.length() > 0) {
                pendingBytes += reply.length();
                pending.add(ByteBuffer.wrap(reply.take()));
            }
            while (!pending.isEmpty()) {
                pendingBytes -= channel.write(pending.peek());
                if (pending.peek().hasRemaining()) {
                    // The client reads slowly. Ask the selector to say when there is room again.
                    if (pendingBytes > MAX_PENDING_OUTPUT && subscriptions() > 0) {
                        close();
                    } else {
                        key.interestOps(SelectionKey.OP_READ | SelectionKey.OP_WRITE);
                    }
                    return;
                }
                pending.poll();
            }
            if (closing) {
                close();
            } else {
                key.interestOps(SelectionKey.OP_READ);
            }
        }

        void close() {
            keyspace.close(this);
            key.cancel();
            try {
                channel.close();
            } catch (IOException ignored) {
                // The socket is gone either way.
            }
        }
    }

    public void run() throws IOException {
        while (!keyspace.stopping) {
            selector.select(100);
            Iterator<SelectionKey> ready = selector.selectedKeys().iterator();
            while (ready.hasNext() && !keyspace.stopping) {
                SelectionKey key = ready.next();
                ready.remove();
                if (key.isValid() && key.isAcceptable()) {
                    accept();
                } else if (key.isValid()) {
                    serve(key, (Connection) key.attachment());
                }
            }
            for (Connection connection : Set.copyOf(dirty)) {
                attempt(connection, connection::flush);
            }
            dirty.clear();
            long now = System.currentTimeMillis();
            if (now >= nextSweep) {
                keyspace.sweep();
                nextSweep = now + 1000;
            }
        }
    }

    /** Makes run() return. Safe to call from any thread. */
    public void stop() {
        keyspace.stopping = true;
        selector.wakeup();
    }

    private interface Step {
        void run() throws IOException;
    }

    /** A broken connection must only take down itself. */
    private void attempt(Connection connection, Step step) {
        try {
            step.run();
        } catch (IOException e) {
            connection.close();
        }
    }

    private void accept() throws IOException {
        SocketChannel channel = listener.accept();
        if (channel != null) {
            channel.configureBlocking(false);
            channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
            keyspace.open(new Connection(channel));
        }
    }

    private void serve(SelectionKey key, Connection connection) {
        if (key.isWritable()) {
            attempt(connection, connection::flush);
        }
        if (key.isValid() && key.isReadable()) {
            attempt(connection, connection::read);
        }
    }

    @Override
    public void close() throws IOException {
        for (SelectionKey key : Set.copyOf(selector.keys())) {
            key.channel().close();
        }
        selector.close();
    }
}
