package miniredis;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** Sends commands and returns replies as readable text, such as [a, (nil), 3]. */
final class RespClient implements AutoCloseable {
    private final Socket socket;
    private final InputStream in;

    RespClient(int port) throws IOException {
        socket = new Socket("127.0.0.1", port);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(10_000);
        in = new BufferedInputStream(socket.getInputStream());
    }

    static byte[] encode(byte[]... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(("*" + args.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
        for (byte[] arg : args) {
            out.writeBytes(("$" + arg.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.writeBytes(arg);
            out.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        return out.toByteArray();
    }

    static byte[] encode(String... args) {
        byte[][] raw = new byte[args.length][];
        for (int i = 0; i < args.length; i++) {
            raw[i] = args[i].getBytes(StandardCharsets.ISO_8859_1);
        }
        return encode(raw);
    }

    void send(byte[] data) throws IOException {
        socket.getOutputStream().write(data);
    }

    String call(String... args) throws IOException {
        send(encode(args));
        return read();
    }

    String read() throws IOException {
        String line = line();
        String rest = line.substring(1);
        switch (line.charAt(0)) {
            case '+', ':':
                return rest;
            case '-':
                return "(error) " + rest;
            case '$': {
                int size = Integer.parseInt(rest);
                if (size < 0) {
                    return "(nil)";
                }
                byte[] data = in.readNBytes(size + 2);
                return '"' + new String(data, 0, size, StandardCharsets.ISO_8859_1) + '"';
            }
            case '*': {
                int size = Integer.parseInt(rest);
                if (size < 0) {
                    return "(nil array)";
                }
                StringBuilder text = new StringBuilder("[");
                for (int i = 0; i < size; i++) {
                    text.append(i == 0 ? "" : ", ").append(read());
                }
                return text.append(']').toString();
            }
            default:
                throw new IOException("bad reply: " + line);
        }
    }

    private String line() throws IOException {
        StringBuilder text = new StringBuilder();
        while (true) {
            int c = in.read();
            if (c < 0) {
                throw new EOFException("connection closed");
            }
            if (c == '\r') {
                in.read();
                return text.toString();
            }
            text.append((char) c);
        }
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
