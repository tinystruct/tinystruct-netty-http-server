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

import java.net.Socket;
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
