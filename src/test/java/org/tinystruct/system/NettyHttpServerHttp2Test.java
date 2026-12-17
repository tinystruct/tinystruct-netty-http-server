package org.tinystruct.system;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.*;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.*;
import io.netty.handler.codec.http2.*;
import io.netty.handler.logging.LogLevel;
import io.netty.handler.stream.ChunkedWriteHandler;
import io.netty.util.CharsetUtil;
import org.junit.jupiter.api.*;
import org.tinystruct.ApplicationContext;
import org.tinystruct.handler.HttpRequestHandler;
import org.tinystruct.handler.HttpStaticFileHandler;
import org.tinystruct.http.Request;
import org.tinystruct.http.Response;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * HTTP/2 over TLS (ALPN) on --h2-port, and cleartext HTTP/2 (prior knowledge and Upgrade: h2c)
 * on --h2c-port, both reaching the same actions and static files as HTTP/1.1.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class NettyHttpServerHttp2Test {

    private static final int HTTP_PORT = 18090;
    private static final int H2_PORT = 18091;
    private static final int H2C_PORT = 18092;

    private final Path staticDir = Paths.get(System.getProperty("user.dir")).resolve("static").toAbsolutePath();
    private boolean createdStaticDir;
    private byte[] css;

    @BeforeAll
    public void setUp() throws Exception {
        createdStaticDir = !Files.exists(staticDir);
        Files.createDirectories(staticDir);
        // Larger than one 16 KB chunk and several HTTP/2 DATA frames.
        css = "body{color:#123456}\n".repeat(5000).getBytes(CharsetUtil.US_ASCII);
        Files.write(staticDir.resolve("h2-test.css"), css);
        Files.write(staticDir.resolve("h2-test.css.gz"), new byte[]{1, 2, 3, 4});

        Settings settings = new Settings();
        settings.set("default.base_url", "/?q=");
        settings.set("default.language", "en_US");
        settings.set("default.server.open_browser", "false");
        settings.set("default.url_rewrite", "enabled"); // /sum routes like /?q=sum
        settings.set("ssl.certificate.path", ""); // self-signed certificate
        settings.set("ssl.key.path", "");
        ApplicationManager.install(new Http2TestApp(), settings);
        ApplicationManager.install(new Dispatcher());
        NettyHttpServer server = new NettyHttpServer();
        ApplicationManager.install(server, settings);

        Thread serverThread = new Thread(() -> {
            try {
                ApplicationContext context = new ApplicationContext();
                context.setAttribute("--server-port", String.valueOf(HTTP_PORT));
                context.setAttribute("--h2-port", String.valueOf(H2_PORT));
                context.setAttribute("--h2c-port", String.valueOf(H2C_PORT));
                server.setContext(context);
                server.start();
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
        serverThread.setDaemon(true);
        serverThread.start();

        for (int port : new int[]{HTTP_PORT, H2_PORT, H2C_PORT}) {
            waitFor(port);
        }
    }

    private static void waitFor(int port) throws InterruptedException {
        for (int i = 0; i < 60; i++) {
            try (Socket ignored = new Socket("localhost", port)) {
                return;
            } catch (Exception e) {
                Thread.sleep(500);
            }
        }
        fail("Port " + port + " did not open within 30 seconds");
    }

    @AfterAll
    public void tearDown() throws Exception {
        Files.deleteIfExists(staticDir.resolve("h2-test.css"));
        Files.deleteIfExists(staticDir.resolve("h2-test.css.gz"));
        if (createdStaticDir) {
            Files.deleteIfExists(staticDir);
        }
    }

    private static HttpClient tlsClient(HttpClient.Version version) throws Exception {
        TrustManager trustAll = new X509ExtendedTrustManager() {
            public void checkClientTrusted(X509Certificate[] c, String a, Socket s) { }
            public void checkServerTrusted(X509Certificate[] c, String a, Socket s) { }
            public void checkClientTrusted(X509Certificate[] c, String a, SSLEngine e) { }
            public void checkServerTrusted(X509Certificate[] c, String a, SSLEngine e) { }
            public void checkClientTrusted(X509Certificate[] c, String a) { }
            public void checkServerTrusted(X509Certificate[] c, String a) { }
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, new TrustManager[]{trustAll}, new SecureRandom());
        return HttpClient.newBuilder().version(version).sslContext(ssl).build();
    }

    private static HttpRequest get(String url, String... headers) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).GET();
        if (headers.length > 0) b.headers(headers);
        return b.build();
    }

    @Test
    void h2PortNegotiatesHttp2ThroughAlpn() throws Exception {
        HttpResponse<String> r = tlsClient(HttpClient.Version.HTTP_2)
                .send(get("https://localhost:" + H2_PORT + "/sum?a=13&b=42"), HttpResponse.BodyHandlers.ofString());
        assertEquals(HttpClient.Version.HTTP_2, r.version());
        assertEquals(200, r.statusCode());
        assertEquals("55", r.body());
        assertTrue(r.headers().firstValue("content-type").orElse("").startsWith("text/plain"));
    }

    @Test
    void http2AuthorityBecomesTheRequestHost() throws Exception {
        HttpResponse<String> r = tlsClient(HttpClient.Version.HTTP_2)
                .send(get("https://localhost:" + H2_PORT + "/host"), HttpResponse.BodyHandlers.ofString());
        assertEquals(HttpClient.Version.HTTP_2, r.version());
        assertEquals("https://localhost:" + H2_PORT + "/", r.body());
    }

    @Test
    void h2PortStillServesHttp11Clients() throws Exception {
        HttpResponse<String> r = tlsClient(HttpClient.Version.HTTP_1_1)
                .send(get("https://localhost:" + H2_PORT + "/sum?a=1&b=2"), HttpResponse.BodyHandlers.ofString());
        assertEquals(HttpClient.Version.HTTP_1_1, r.version());
        assertEquals("3", r.body());
    }

    @Test
    void manyConcurrentStreamsOnOneConnectionKeepTheirOwnAnswers() throws Exception {
        HttpClient client = tlsClient(HttpClient.Version.HTTP_2);
        // Warm-up so the following requests share one negotiated HTTP/2 connection.
        client.send(get("https://localhost:" + H2_PORT + "/sum?a=0&b=0"), HttpResponse.BodyHandlers.ofString());
        List<CompletableFuture<HttpResponse<String>>> futures = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            futures.add(client.sendAsync(get("https://localhost:" + H2_PORT + "/sum?a=" + i + "&b=1000"),
                    HttpResponse.BodyHandlers.ofString()));
        }
        for (int i = 0; i < futures.size(); i++) {
            HttpResponse<String> r = futures.get(i).get(30, TimeUnit.SECONDS);
            assertEquals(HttpClient.Version.HTTP_2, r.version());
            assertEquals(String.valueOf(i + 1000), r.body(), "stream " + i);
        }
    }

    @Test
    void staticFilesAndPrecompressedTwinsOverHttp2() throws Exception {
        HttpClient client = tlsClient(HttpClient.Version.HTTP_2);
        HttpResponse<byte[]> plain = client.send(get("https://localhost:" + H2_PORT + "/h2-test.css"),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(HttpClient.Version.HTTP_2, plain.version());
        assertEquals(200, plain.statusCode());
        assertEquals("text/css", plain.headers().firstValue("content-type").orElse(""));
        assertArrayEquals(css, plain.body());

        HttpResponse<byte[]> gz = client.send(get("https://localhost:" + H2_PORT + "/h2-test.css",
                "Accept-Encoding", "br;q=1, gzip;q=0.8"), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals("gzip", gz.headers().firstValue("content-encoding").orElse(""));
        assertArrayEquals(new byte[]{1, 2, 3, 4}, gz.body());

        assertEquals(404, client.send(get("https://localhost:" + H2_PORT + "/missing-h2.css"),
                HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    @Test
    void staticThenDynamicOverTlsHttp11() throws Exception {
        // One client, so the JDK pools the keep-alive connection: the second static request and the
        // dynamic one go through the ChunkedWriteHandler the first static request attached.
        HttpClient client = tlsClient(HttpClient.Version.HTTP_1_1);
        for (int i = 0; i < 2; i++) {
            HttpResponse<byte[]> plain = client.send(get("https://localhost:" + H2_PORT + "/h2-test.css"),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(HttpClient.Version.HTTP_1_1, plain.version());
            assertEquals(200, plain.statusCode());
            assertEquals("text/css", plain.headers().firstValue("content-type").orElse(""));
            assertArrayEquals(css, plain.body());
        }

        HttpResponse<String> sum = client.send(get("https://localhost:" + H2_PORT + "/sum?a=20&b=22"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(HttpClient.Version.HTTP_1_1, sum.version());
        assertEquals(200, sum.statusCode());
        assertEquals("42", sum.body());

        HttpResponse<byte[]> again = client.send(get("https://localhost:" + H2_PORT + "/h2-test.css"),
                HttpResponse.BodyHandlers.ofByteArray());
        assertArrayEquals(css, again.body());
    }

    @Test
    void h2cPortUpgradesHttp11ClientsThatAskForIt() throws Exception {
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).build();
        HttpResponse<String> first = client.send(get("http://localhost:" + H2C_PORT + "/sum?a=2&b=3"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals("5", first.body());
        assertEquals(HttpClient.Version.HTTP_2, first.version());
        HttpResponse<String> second = client.send(get("http://localhost:" + H2C_PORT + "/sum?a=4&b=5"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(HttpClient.Version.HTTP_2, second.version());
        assertEquals("9", second.body());
    }

    @Test
    void h2cPortServesPlainHttp11() throws Exception {
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        HttpResponse<String> r = client.send(get("http://localhost:" + H2C_PORT + "/sum?a=6&b=7"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(HttpClient.Version.HTTP_1_1, r.version());
        assertEquals("13", r.body());
    }

    @Test
    void h2cPortServesHttp2WithPriorKnowledge() throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        try {
            Channel connection = new Bootstrap().group(group).channel(NioSocketChannel.class)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(Http2FrameCodecBuilder.forClient().build(),
                                    new Http2MultiplexHandler(new ChannelInboundHandlerAdapter()));
                        }
                    })
                    .connect("localhost", H2C_PORT).sync().channel();

            List<CompletableFuture<String>> answers = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                CompletableFuture<String> answer = new CompletableFuture<>();
                answers.add(answer);
                Http2StreamChannel stream = new Http2StreamChannelBootstrap(connection)
                        .handler(new ChannelInitializer<Http2StreamChannel>() {
                            @Override
                            protected void initChannel(Http2StreamChannel ch) {
                                ch.pipeline().addLast(new Http2StreamFrameToHttpObjectCodec(false),
                                        new HttpObjectAggregator(1 << 20),
                                        new SimpleChannelInboundHandler<FullHttpResponse>() {
                                            @Override
                                            protected void channelRead0(ChannelHandlerContext ctx, FullHttpResponse msg) {
                                                answer.complete(msg.status().code() + " " + msg.content().toString(CharsetUtil.UTF_8));
                                            }
                                        });
                            }
                        }).open().sync().getNow();
                FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/sum?a=" + i + "&b=100");
                request.headers().set(HttpHeaderNames.HOST, "localhost:" + H2C_PORT);
                request.headers().set(HttpConversionUtil.ExtensionHeaderNames.SCHEME.text(), "http");
                stream.writeAndFlush(request);
            }
            for (int i = 0; i < answers.size(); i++) {
                assertEquals("200 " + (i + 100), answers.get(i).get(10, TimeUnit.SECONDS), "stream " + i);
            }
            connection.close().sync();
        } finally {
            group.shutdownGracefully().sync();
        }
    }

    @Test
    void pipelinesDoNotAttachChunkedWriteHandlerUpfront() {
        NettyHttpServer.Pipelines pipelines = new NettyHttpServer.Pipelines(
                false, LogLevel.INFO, 1024 * 1024, null, new HttpStaticFileHandler(List.of(staticDir)), 256);
        HttpRequestHandler requestHandler = new HttpRequestHandler(new Settings(), null, false);

        EmbeddedChannel http1 = new EmbeddedChannel();
        pipelines.http1(http1, null, requestHandler);
        assertNull(http1.pipeline().get(ChunkedWriteHandler.class));
        assertNotNull(http1.pipeline().get(HttpStaticFileHandler.class));
        http1.finishAndReleaseAll();

        EmbeddedChannel h2c = new EmbeddedChannel();
        pipelines.h2c(h2c, requestHandler);
        assertNull(h2c.pipeline().get(ChunkedWriteHandler.class));
        assertNotNull(h2c.pipeline().get(HttpStaticFileHandler.class));
        h2c.finishAndReleaseAll();
    }

    @Test
    void httpPortStaysHttp11Only() throws Exception {
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).build();
        HttpResponse<String> r = client.send(get("http://localhost:" + HTTP_PORT + "/sum?a=1&b=1"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(HttpClient.Version.HTTP_1_1, r.version(), "the primary port does not upgrade");
        assertEquals("2", r.body());
    }

    public static class Http2TestApp extends org.tinystruct.AbstractApplication {
        @Override
        public void init() {
            this.setTemplateRequired(false);
        }

        @Override
        public String version() {
            return "test";
        }

        @org.tinystruct.system.annotation.Action("host")
        public String host() {
            return String.valueOf(getContext().getAttribute(org.tinystruct.http.Constants.HTTP_HOST));
        }

        @org.tinystruct.system.annotation.Action("sum")
        public String sum(Request<?, ?> request, Response<?, ?> response) {
            response.addHeader("Content-Type", "text/plain; charset=UTF-8");
            long a = Long.parseLong(request.getParameter("a"));
            long b = Long.parseLong(request.getParameter("b"));
            return Long.toString(a + b);
        }
    }
}
