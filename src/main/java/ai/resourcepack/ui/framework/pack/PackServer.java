package ai.resourcepack.ui.framework.pack;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Serves the pack over HTTP from the server itself, at {@code /pack.zip}, when
 * {@code resource-pack.mode} is {@code serve} or an upload to the pack host failed.
 *
 * <p>A small HTTP/1.1 server of its own, one GET or HEAD per connection, and
 * bounded at every step, because anybody on the internet can reach it. It was
 * the JDK's {@code HttpServer} on eight threads until 0.8.9: that server reads
 * a request on its worker thread with no time limit (its only timeouts are
 * JVM-wide properties, which would change every other plugin's server too), so
 * eight connections that sent nothing held every worker and no player could
 * download the pack until they went away. Now:
 * <ul>
 *   <li>{@link #WORKERS} downloads at once and a queue of {@link #QUEUE} behind
 *       them for at most {@link #QUEUED_MS}; past that a connection is closed;</li>
 *   <li>{@link #REQUEST_MS} to send the request;</li>
 *   <li>a download that takes nothing for {@link #STALL_MS} is cut off, and
 *       none may run longer than {@link #RESPONSE_MS};</li>
 *   <li>one address holds at most {@link #PER_ADDRESS} connections, waiting or
 *       served, except loopback and private addresses, which is where every
 *       player comes from behind a reverse proxy.</li>
 * </ul>
 */
final class PackServer implements AutoCloseable {

    static final String PATH = "/pack.zip";
    static final int WORKERS = 16;
    static final int QUEUE = 512;
    static final int PER_ADDRESS = 6;
    static final long REQUEST_MS = TimeUnit.SECONDS.toMillis(10);
    static final long STALL_MS = TimeUnit.SECONDS.toMillis(30);
    static final long RESPONSE_MS = TimeUnit.MINUTES.toMillis(30);
    static final long QUEUED_MS = TimeUnit.MINUTES.toMillis(5);
    private static final int MAX_HEAD = 16 * 1024;
    private static final int CHUNK = 64 * 1024;

    private final ServerSocket socket;
    private final ThreadPoolExecutor workers;
    private final ScheduledExecutorService watchdog;
    private final Set<Connection> open = ConcurrentHashMap.newKeySet();
    private final Map<InetAddress, AtomicInteger> perAddress = new ConcurrentHashMap<>();
    private final Supplier<byte[]> pack;

    /**
     * Listens on {@code bind:port} (every address when {@code bind} is blank)
     * and serves whatever {@code pack} answers at the moment each download starts.
     */
    PackServer(String bind, int port, Supplier<byte[]> pack) throws IOException {
        this.pack = pack;
        socket = new ServerSocket();
        socket.setReuseAddress(true);
        try {
            socket.bind(bind.isBlank() ? new InetSocketAddress(port) : new InetSocketAddress(bind, port), 128);
        } catch (IOException e) {
            socket.close();
            throw e;
        }
        workers = new ThreadPoolExecutor(WORKERS, WORKERS, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(QUEUE),
                daemon("MCGUI-pack"), new ThreadPoolExecutor.AbortPolicy());
        workers.allowCoreThreadTimeOut(true);
        watchdog = Executors.newSingleThreadScheduledExecutor(daemon("MCGUI-pack-watchdog"));
        watchdog.scheduleWithFixedDelay(this::enforceDeadlines, 1, 1, TimeUnit.SECONDS);
        daemon("MCGUI-pack-accept").newThread(this::accept).start();
    }

    /** The port it listens on. */
    int port() {
        return socket.getLocalPort();
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // closing anyway
        }
        workers.shutdownNow();
        watchdog.shutdownNow();
        for (Connection connection : open) {
            connection.close();
        }
    }

    private static ThreadFactory daemon(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    /** One client, from the moment it is accepted until it is closed. */
    private static final class Connection {
        final Socket client;
        final InetAddress address;
        final boolean counted;
        volatile long queuedBy = System.currentTimeMillis() + QUEUED_MS;
        volatile long requestBy = Long.MAX_VALUE;
        volatile long responseBy = Long.MAX_VALUE;
        volatile long progress = Long.MAX_VALUE;

        Connection(Socket client, InetAddress address, boolean counted) {
            this.client = client;
            this.address = address;
            this.counted = counted;
        }

        void close() {
            try {
                client.close();
            } catch (IOException ignored) {
                // already closed
            }
        }
    }

    private void accept() {
        while (!socket.isClosed()) {
            Socket client;
            try {
                client = socket.accept();
            } catch (IOException e) {
                if (socket.isClosed()) {
                    return;
                }
                continue;
            }
            InetAddress address = client.getInetAddress();
            boolean counted = !(address.isLoopbackAddress() || address.isSiteLocalAddress() || address.isLinkLocalAddress());
            if (counted && perAddress.computeIfAbsent(address, a -> new AtomicInteger()).incrementAndGet() > PER_ADDRESS) {
                release(address);
                try {
                    client.close();
                } catch (IOException ignored) {
                    // already closed
                }
                continue;
            }
            Connection connection = new Connection(client, address, counted);
            open.add(connection);
            try {
                workers.execute(() -> answer(connection));
            } catch (RejectedExecutionException full) {
                finish(connection);
            }
        }
    }

    /** Closes whatever has run out of time: waiting too long, sending nothing, or taking nothing. */
    private void enforceDeadlines() {
        long now = System.currentTimeMillis();
        for (Connection connection : open) {
            if (now > connection.queuedBy || now > connection.requestBy || now > connection.responseBy
                    || now - connection.progress > STALL_MS) {
                connection.close();
            }
        }
    }

    private void release(InetAddress address) {
        perAddress.computeIfPresent(address, (a, count) -> count.decrementAndGet() <= 0 ? null : count);
    }

    private void finish(Connection connection) {
        connection.close();
        if (open.remove(connection) && connection.counted) {
            release(connection.address);
        }
    }

    private void answer(Connection connection) {
        try {
            long started = System.currentTimeMillis();
            connection.queuedBy = Long.MAX_VALUE;
            connection.requestBy = started + REQUEST_MS;
            connection.client.setSoTimeout((int) REQUEST_MS);
            String[] request = requestLine(new BufferedInputStream(connection.client.getInputStream()));
            connection.requestBy = Long.MAX_VALUE;
            connection.responseBy = started + RESPONSE_MS;
            connection.progress = System.currentTimeMillis();
            OutputStream out = connection.client.getOutputStream();
            if (request == null || request.length < 2) {
                status(out, "400 Bad Request");
                return;
            }
            boolean head = request[0].equals("HEAD");
            if (!head && !request[0].equals("GET")) {
                status(out, "405 Method Not Allowed");
                return;
            }
            byte[] zip = pack.get();
            // Only one file exists; anything else is a probe.
            if (zip == null || !PATH.equals(pathOf(request[1]))) {
                status(out, "404 Not Found");
                return;
            }
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\nCache-Control: no-store\r\nContent-Length: " + zip.length
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            if (!head) {
                for (int at = 0; at < zip.length; at += CHUNK) {
                    out.write(zip, at, Math.min(CHUNK, zip.length - at));
                    connection.progress = System.currentTimeMillis();
                }
            }
            out.flush();
        } catch (IOException ignored) {
            // A client that went away, or ran out of time.
        } finally {
            finish(connection);
        }
    }

    private static String pathOf(String target) {
        try {
            return URI.create(target).getPath();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static void status(OutputStream out, String status) throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    /** The request line's words, after reading the headers to the blank line; null when there is none or it is too long. */
    private static String[] requestLine(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        String first = null;
        int total = 0;
        int c;
        while ((c = in.read()) >= 0) {
            if (++total > MAX_HEAD) {
                return null;
            }
            if (c == '\n') {
                String text = line.toString().strip();
                if (text.isEmpty()) {
                    return first == null ? null : first.split(" ");
                }
                if (first == null) {
                    first = text;
                }
                line.setLength(0);
            } else {
                line.append((char) c);
            }
        }
        return null;
    }
}
