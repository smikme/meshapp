package com.meshtastic.client.rpc;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the single-client slot and its diagnostics over real loopback TCP. */
@Timeout(10)
class DirectRpcServerDiagnosticsTest {

    private static final Gson GSON = new Gson();

    private final RpcAccessKey accessKey = RpcAccessKey.generate();
    private final LinkedBlockingQueue<String> messages = new LinkedBlockingQueue<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(DirectRpcServer.class);
    private final AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
            messages.add(event.getFormattedMessage());
        }
    };
    private DirectRpcServer server;

    @BeforeEach
    void setUp() throws Exception {
        appender.start();
        logger.addAppender(appender);
        server = DirectRpcServer.start(InetAddress.getLoopbackAddress(), 0, accessKey,
                new RpcMethodRegistry().register("echo", (params, _) -> CompletableFuture.completedFuture(params)),
                Runnable::run);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
        logger.detachAppender(appender);
        appender.stop();
    }

    @Test
    void rejectionIdentifiesBothConnectionsAndLeavesOriginalClientUsable() throws Exception {
        try (DirectRpcClient first = connect()) {
            String connected = awaitLog("Direct RPC client connected:");
            assertTrue(connected.contains("transport=direct-rpc-server-session-1"), connected);
            String activeRemote = connected.split("remote=", 2)[1].split(",", 2)[0];

            JsonObject payload = new JsonObject();
            payload.addProperty("secret", "private-message-not-for-logs");
            assertEquals(payload, first.call("echo", payload).get(2, TimeUnit.SECONDS));

            try (Socket second = new Socket(InetAddress.getLoopbackAddress(), server.getPort())) {
                second.setSoTimeout(2_000);
                assertEquals(-1, second.getInputStream().read(), "Second client is closed before authentication");
                String rejected = awaitLog("Rejecting direct RPC client:");
                assertTrue(rejected.contains("incomingConnectionId=2"), rejected);
                assertTrue(rejected.contains("incomingRemote=" + second.getLocalSocketAddress()), rejected);
                assertTrue(rejected.contains("remote=" + activeRemote), rejected);
                assertTrue(rejected.contains("transport=direct-rpc-server-session-1"), rejected);
                assertTrue(rejected.contains("receivedFrames=1"), rejected);
                assertTrue(rejected.contains("sentFrames=1"), rejected);
                assertFalse(rejected.contains("lastReceiveAgoMs=-1"), rejected);
                assertFalse(rejected.contains("private-message-not-for-logs"), rejected);
                assertFalse(rejected.contains(accessKey.value()), rejected);
            }

            assertTrue(server.hasActiveClient());
            assertEquals(payload, first.call("echo", payload).get(2, TimeUnit.SECONDS));
        }
        awaitLog("Direct RPC client disconnected:");
    }

    @Test
    void orderlyClientCloseReleasesSlotAndLogsEof() throws Exception {
        try (DirectRpcClient ignored = connect()) {
            awaitLog("Direct RPC client connected:");
            assertTrue(server.hasActiveClient());
        }

        String disconnected = awaitLog("Direct RPC client disconnected:");
        assertTrue(disconnected.contains("closeReason=remote_eof"), disconnected);
        InetSocketAddress localAddress = new InetSocketAddress(
                InetAddress.getLoopbackAddress().getHostAddress(), server.getPort());
        assertTrue(disconnected.contains("local=" + localAddress), disconnected);
        assertFalse(server.hasActiveClient());
        assertReconnects();
    }

    @Test
    void tcpResetReleasesSlotAndLogsReadFailure() throws Exception {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getPort())) {
            authenticate(socket);
            awaitLog("Direct RPC client connected:");
            assertTrue(server.hasActiveClient());
            socket.setSoLinger(true, 0);
        }

        String disconnected = awaitLog("Direct RPC client disconnected:");
        assertTrue(disconnected.contains("closeReason=read_error:SocketException"), disconnected);
        assertFalse(server.hasActiveClient());
        assertReconnects();
    }

    private DirectRpcClient connect() throws Exception {
        return DirectRpcClient.connect(InetAddress.getLoopbackAddress().getHostAddress(), server.getPort(),
                accessKey, Duration.ofSeconds(2));
    }

    private void assertReconnects() throws Exception {
        try (DirectRpcClient next = connect()) {
            assertEquals(new JsonObject(), next.call("echo", new JsonObject()).get(2, TimeUnit.SECONDS));
            String connected = awaitLog("Direct RPC client connected:");
            assertTrue(connected.contains("transport=direct-rpc-server-session-2"), connected);
            assertTrue(server.hasActiveClient());
        }
        awaitLog("Direct RPC client disconnected:");
    }

    private void authenticate(Socket socket) throws Exception {
        socket.setSoTimeout(2_000);
        BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
        JsonObject challenge = JsonParser.parseString(reader.readLine()).getAsJsonObject();
        String nonce = challenge.get("nonce").getAsString();
        String clientNonce = RpcAccessKey.newNonce();
        JsonObject response = new JsonObject();
        response.addProperty("type", "auth_response");
        response.addProperty("version", 2);
        response.addProperty("clientNonce", clientNonce);
        response.addProperty("proof", accessKey.clientProof(nonce, clientNonce));
        GSON.toJson(response, writer);
        writer.newLine();
        writer.flush();
        JsonObject result = JsonParser.parseString(reader.readLine()).getAsJsonObject();
        assertEquals("auth_ok", result.get("type").getAsString());
        assertTrue(accessKey.verifyServerProof(nonce, clientNonce, result.get("proof").getAsString()));
    }

    private String awaitLog(String prefix) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            String message = messages.poll(Math.max(1L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            if (message != null && message.startsWith(prefix)) {
                return message;
            }
        }
        throw new AssertionError("Missing log: " + prefix);
    }
}
