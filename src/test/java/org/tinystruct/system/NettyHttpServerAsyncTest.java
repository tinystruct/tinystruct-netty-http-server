package org.tinystruct.system;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.tinystruct.AbstractApplication;
import org.tinystruct.ApplicationContext;
import org.tinystruct.http.Header;
import org.tinystruct.http.Response;
import org.tinystruct.net.URLRequest;
import org.tinystruct.net.URLResponse;
import org.tinystruct.net.handlers.HTTPHandler;
import org.tinystruct.system.annotation.Action;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class NettyHttpServerAsyncTest {

    private static final int TEST_PORT = 18082;
    private static final String BASE_URL = "http://localhost:" + TEST_PORT;
    private NettyHttpServer httpServer;
    private Thread serverThread;
    private AsyncApp app;

    @BeforeAll
    public void setUp() throws Exception {
        Settings settings = new Settings();
        settings.set("default.base_url", "/?q=");
        settings.set("default.url_rewrite", "enabled");
        settings.set("default.language", "en_US");
        settings.set("charset", "utf-8");
        settings.set("server.virtual_threads", "true");

        this.app = new AsyncApp();
        ApplicationManager.install(this.app, settings);
        ApplicationManager.install(new Dispatcher());

        this.httpServer = new NettyHttpServer();
        ApplicationManager.install(this.httpServer, settings);

        serverThread = new Thread(() -> {
            try {
                ApplicationContext context = new ApplicationContext();
                context.setAttribute("--server-port", String.valueOf(TEST_PORT));
                ApplicationManager.call("start", context, Action.Mode.CLI);
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
        serverThread.setDaemon(true);
        serverThread.start();

        boolean started = false;
        for (int i = 0; i < 30; i++) {
            try (Socket socket = new Socket("localhost", TEST_PORT)) {
                started = true;
                break;
            } catch (Exception e) {
                Thread.sleep(500);
            }
        }
        if (!started) {
            throw new RuntimeException("NettyHttpServer failed to start within 15 seconds");
        }
        Thread.sleep(300);
    }

    @AfterAll
    public void tearDown() {
        if (httpServer != null) {
            httpServer.stop();
        }
        if (app != null) {
            ApplicationManager.uninstall(app);
        }
        if (serverThread != null && serverThread.isAlive()) {
            serverThread.interrupt();
        }
    }

    @Test
    public void testAsyncActionRunsOffEventLoop() throws Exception {
        URLResponse response = get("/async/thread");
        assertEquals(200, response.getStatusCode());
        String threadName = response.getBody();
        assertNotNull(threadName);
        assertFalse(threadName.contains("EventLoopGroup"),
                "Async action should not execute on Netty EventLoop thread, got: " + threadName);
    }

    @Test
    public void testZeroDelayReturnsImmediately() throws Exception {
        URLResponse response = get("/delay/0");
        assertEquals(200, response.getStatusCode());
        assertEquals("0", response.getBody());
    }

    @Test
    public void testConcurrentAsyncDelaysDoNotBlockEventLoop() throws Exception {
        int concurrency = 16;
        int delayMs = 200;
        ExecutorService clients = Executors.newFixedThreadPool(concurrency);
        // One shared client: HTTPHandler builds a new HttpClient per request, and on a cold
        // JVM that setup alone takes seconds for 16 parallel calls, which would hide what
        // this test measures (server-side parallelism of async actions).
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        try {
            // Warm-up round so class loading, JIT and connection setup are not timed.
            List<Callable<HttpResponse<String>>> warmUp = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                warmUp.add(() -> send(client, "/delay/0"));
            }
            for (Future<HttpResponse<String>> f : clients.invokeAll(warmUp)) {
                assertEquals(200, f.get(5, TimeUnit.SECONDS).statusCode());
            }

            List<Callable<HttpResponse<String>>> tasks = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                tasks.add(() -> send(client, "/delay/" + delayMs));
            }
            long startNanos = System.nanoTime();
            List<Future<HttpResponse<String>>> futures = clients.invokeAll(tasks);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            for (Future<HttpResponse<String>> f : futures) {
                HttpResponse<String> r = f.get(5, TimeUnit.SECONDS);
                assertEquals(200, r.statusCode());
                assertEquals(String.valueOf(delayMs), r.body());
            }
            assertTrue(elapsedMs < concurrency * delayMs / 2,
                    "16 concurrent 200ms async requests should run in parallel, took " + elapsedMs + " ms");
        } finally {
            clients.shutdownNow();
        }
    }

    @Test
    public void testPipelinedResponsesKeepRequestOrderBehindAsyncAction() throws Exception {
        try (Socket socket = new Socket("localhost", TEST_PORT)) {
            socket.setSoTimeout(5000);
            // A slow async request, then a synchronous one, written together on one connection.
            String requests = "GET /delay/150 HTTP/1.1\r\nHost: localhost\r\n\r\n"
                    + "GET /sync/ping HTTP/1.1\r\nHost: localhost\r\n\r\n";
            OutputStream out = socket.getOutputStream();
            out.write(requests.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            InputStream in = socket.getInputStream();
            assertEquals("150", readBody(in), "the async response comes first");
            assertEquals("pong", readBody(in), "the later sync response does not overtake it");
        }
    }

    /** Reads one Content-Length framed HTTP/1.1 response and returns its body. */
    private static String readBody(InputStream in) throws Exception {
        StringBuilder head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            int b = in.read();
            if (b < 0) {
                throw new IllegalStateException("connection closed in headers: " + head);
            }
            head.append((char) b);
        }
        int length = -1;
        for (String line : head.toString().split("\r\n")) {
            if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                length = Integer.parseInt(line.substring(15).trim());
            }
        }
        assertTrue(length >= 0, "response has Content-Length: " + head);
        byte[] body = in.readNBytes(length);
        return new String(body, StandardCharsets.UTF_8);
    }

    private HttpResponse<String> send(HttpClient client, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(BASE_URL + path)).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private URLResponse get(String path) throws Exception {
        URLRequest request = new URLRequest(URI.create(BASE_URL + path).toURL());
        request.setMethod("GET");
        HTTPHandler handler = new HTTPHandler();
        return handler.handleRequest(request);
    }

    public static class AsyncApp extends AbstractApplication {
        @Override
        public void init() {
            this.setTemplateRequired(false);
        }

        @Override
        public String version() {
            return "1.0";
        }

        @Action(value = "async/thread", isAsync = true)
        public String threadName(Response<?, ?> response) {
            if (response != null) {
                response.addHeader(Header.CONTENT_TYPE.name(), "text/plain; charset=UTF-8");
            }
            String name = Thread.currentThread().getName();
            return name.isEmpty() ? "virtual-thread" : name;
        }

        @Action("sync/ping")
        public String ping(Response<?, ?> response) {
            if (response != null) {
                response.addHeader(Header.CONTENT_TYPE.name(), "text/plain; charset=UTF-8");
            }
            return "pong";
        }

        @Action(value = "delay", isAsync = true)
        public String delay(int ms, Response<?, ?> response) throws Exception {
            if (ms > 0) {
                Thread.sleep(ms);
            }
            if (response != null) {
                response.addHeader(Header.CONTENT_TYPE.name(), "text/plain; charset=UTF-8");
            }
            return Integer.toString(ms);
        }
    }
}
