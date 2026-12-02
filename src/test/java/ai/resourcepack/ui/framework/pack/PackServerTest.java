package ai.resourcepack.ui.framework.pack;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The pack served from the server's own port (PackServer): the one file, and never held up by clients that send nothing. */
class PackServerTest {

    private PackServer server;
    private final List<Socket> idle = new ArrayList<>();

    @AfterEach
    void stop() throws IOException {
        for (Socket socket : idle) {
            socket.close();
        }
        if (server != null) {
            server.close();
        }
    }

    /** The status line and headers, then the body. */
    private static String[] head(int port, String request) throws IOException {
        byte[][] got = ask(port, request);
        return new String(got[0], StandardCharsets.ISO_8859_1).split("\r\n");
    }

    private static byte[][] ask(int port, String request) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            byte[] all = socket.getInputStream().readAllBytes();
            int split = new String(all, StandardCharsets.ISO_8859_1).indexOf("\r\n\r\n");
            byte[] body = new byte[all.length - split - 4];
            System.arraycopy(all, split + 4, body, 0, body.length);
            byte[] top = new byte[split];
            System.arraycopy(all, 0, top, 0, split);
            return new byte[][]{top, body};
        }
    }

    @Test
    void servesTheCurrentPackAndNothingElse() throws IOException {
        byte[] first = new byte[300_000];
        new Random(3).nextBytes(first);
        AtomicReference<byte[]> pack = new AtomicReference<>(first);
        server = new PackServer("127.0.0.1", 0, pack::get);
        int port = server.port();

        assertArrayEquals(first, ask(port, "GET /pack.zip HTTP/1.1\r\nHost: x\r\n\r\n")[1]);
        assertTrue(head(port, "GET /pack.zip?v=2 HTTP/1.1\r\n\r\n")[0].startsWith("HTTP/1.1 200"));
        assertTrue(head(port, "GET /other.zip HTTP/1.1\r\n\r\n")[0].startsWith("HTTP/1.1 404"));
        assertTrue(head(port, "POST /pack.zip HTTP/1.1\r\n\r\n")[0].startsWith("HTTP/1.1 405"));

        // A rebuilt pack (another plugin's shader merged in) is what the next download gets.
        byte[] second = "rebuilt".getBytes(StandardCharsets.US_ASCII);
        pack.set(second);
        assertArrayEquals(second, ask(port, "GET /pack.zip HTTP/1.1\r\n\r\n")[1]);
    }

    @Test
    void connectionsThatSendNothingDoNotBlockADownload() throws IOException {
        byte[] zip = "a pack".getBytes(StandardCharsets.US_ASCII);
        server = new PackServer("127.0.0.1", 0, () -> zip);
        int port = server.port();
        // More than the old server's eight workers, each holding one open part-way through a request.
        for (int i = 0; i < 12; i++) {
            Socket socket = new Socket("127.0.0.1", port);
            socket.getOutputStream().write('G');
            idle.add(socket);
        }
        long started = System.currentTimeMillis();
        assertArrayEquals(zip, ask(port, "GET /pack.zip HTTP/1.1\r\n\r\n")[1]);
        assertTrue(System.currentTimeMillis() - started < 3_000, "the download waited behind idle connections");
    }
}
