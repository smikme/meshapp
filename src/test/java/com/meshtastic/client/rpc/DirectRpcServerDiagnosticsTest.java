package com.meshtastic.client.rpc;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the single-client slot and its diagnostics over real loopback TCP. */
@Timeout(10)
class DirectRpcServerDiagnosticsTest {

    private static final Gson GSON = new Gson();

    private final RpcAccessKey accessKey = RpcAccessKey.generate();
    private final List<String> messages = new ArrayList<>();
    private final CompletableFuture<Void> pendingCallReceived = new CompletableFuture<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(DirectRpcServer.class);
    private final AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
            synchronized (messages) {
                messages.add(event.getFormattedMessage());
                messages.notifyAll();
            }
        }
    };
    private DirectRpcServer server;

    @BeforeEach
    void setUp() throws Exception {
        appender.start();
        logger.addAppender(appender);
        server = DirectRpcServer.start(InetAddress.getLoopbackAddress(), 0, accessKey,
                new RpcMethodRegistry()
                        .register("echo", (params, _) -> CompletableFuture.completedFuture(params))
                        .register("waitForDisconnect", (_, _) -> {
                            pendingCallReceived.complete(null);
                            return new CompletableFuture<>();
                        }),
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
    void authenticatedReconnectReplacesOpenClientAndIdentifiesBothConnections() throws Exception {
        try (DirectRpcClient first = connect()) {
            String connected = awaitLog("Direct RPC client connected:");
            assertTrue(connected.contains("transport=direct-rpc-server-session-1"), connected);
            String activeRemote = connected.split("remote=", 2)[1].split(",", 2)[0];

            JsonObject payload = new JsonObject();
            payload.addProperty("secret", "private-message-not-for-logs");
            assertEquals(payload, first.call("echo", payload).get(2, TimeUnit.SECONDS));
            CompletableFuture<JsonElement> pendingCall = startPendingCall(first);

            try (DirectRpcClient second = connect()) {
                String replaced = awaitLog("Replacing direct RPC client after successful authentication:");
                assertTrue(replaced.contains("incomingConnectionId=2"), replaced);
                assertTrue(replaced.contains("remote=" + activeRemote), replaced);
                assertTrue(replaced.contains("transport=direct-rpc-server-session-1"), replaced);
                assertTrue(replaced.contains("receivedFrames=2"), replaced);
                assertTrue(replaced.contains("sentFrames=1"), replaced);
                assertFalse(replaced.contains("lastReceiveAgoMs=-1"), replaced);
                assertFalse(replaced.contains("private-message-not-for-logs"), replaced);
                assertFalse(replaced.contains(accessKey.value()), replaced);

                String nextConnected = awaitLog("Direct RPC client connected:");
                String nextRemote = nextConnected.split("remote=", 2)[1].split(",", 2)[0];
                assertTrue(replaced.contains("incomingRemote=" + nextRemote), replaced);
                assertNotEquals(activeRemote, nextRemote);
                awaitLog("Direct RPC client disconnected:");
                awaitDisconnected(first, pendingCall);

                // The old session's watcher must not clear the replacement.
                assertTrue(server.hasActiveClient());
                assertEquals(payload, second.call("echo", payload).get(2, TimeUnit.SECONDS));
                CompletableFuture<String> event = new CompletableFuture<>();
                second.addEventListener((name, _) -> event.complete(name));
                server.publishEvent("after.reconnect", new JsonObject());
                assertEquals("after.reconnect", event.get(2, TimeUnit.SECONDS));
            }
        }
        awaitLog("Direct RPC client disconnected:");
    }

    @Test
    void wrongAccessKeyDoesNotReplaceActiveClient() throws Exception {
        try (DirectRpcClient first = connect()) {
            awaitLog("Direct RPC client connected:");
            IOException error = assertThrows(IOException.class, () -> {
                try (DirectRpcClient ignored = DirectRpcClient.connect(
                        InetAddress.getLoopbackAddress().getHostAddress(), server.getPort(),
                        RpcAccessKey.generate(), Duration.ofSeconds(2))) {
                    fail("Wrong access key must not replace the active session");
                }
            });
            assertTrue(error.getMessage().contains("invalid access key"));
            awaitLog("Direct RPC client handshake failed:");
            assertTrue(server.hasActiveClient());
            assertEquals(new JsonObject(), first.call("echo", new JsonObject()).get(2, TimeUnit.SECONDS));
            synchronized (messages) {
                assertTrue(messages.stream().noneMatch(message -> message.startsWith("Replacing direct RPC client")));
            }
        }
        awaitLog("Direct RPC client disconnected:");
    }

    @Test
    void silentHandshakeTimesOutWithoutEvictingOrTimingOutActiveClient() throws Exception {
        try (DirectRpcClient first = connect()) {
            awaitLog("Direct RPC client connected:");
            try (Socket silent = new Socket(InetAddress.getLoopbackAddress(), server.getPort())) {
                silent.setSoTimeout(7_000);
                BufferedReader reader = new BufferedReader(new InputStreamReader(silent.getInputStream(), StandardCharsets.UTF_8));
                assertEquals("auth_challenge", JsonParser.parseString(reader.readLine()).getAsJsonObject()
                        .get("type").getAsString());
                assertEquals(new JsonObject(), first.call("echo", new JsonObject()).get(2, TimeUnit.SECONDS));
                assertNull(reader.readLine(), "Silent handshake must be closed by the server");
                String failure = awaitLog("Direct RPC client handshake failed:");
                assertTrue(failure.contains("SocketTimeoutException"), failure);
            }
            // Only the pending handshake has a read timeout; the authenticated
            // client remains usable after the same interval without traffic.
            assertTrue(first.isOpen());
            assertTrue(server.hasActiveClient());
            assertEquals(new JsonObject(), first.call("echo", new JsonObject()).get(2, TimeUnit.SECONDS));
            CompletableFuture<JsonElement> pendingCall = startPendingCall(first);
            try (DirectRpcClient next = connect()) {
                awaitLog("Direct RPC client connected:");
                awaitLog("Direct RPC client disconnected:");
                awaitDisconnected(first, pendingCall);
                assertEquals(new JsonObject(), next.call("echo", new JsonObject()).get(2, TimeUnit.SECONDS));
            }
        }
        awaitLog("Direct RPC client disconnected:");
    }

    @Test
    void serverShutdownClosesPendingHandshakeAndActiveClient() throws Exception {
        try (DirectRpcClient first = connect();
             Socket pending = new Socket(InetAddress.getLoopbackAddress(), server.getPort())) {
            awaitLog("Direct RPC client connected:");
            pending.setSoTimeout(2_000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(pending.getInputStream(), StandardCharsets.UTF_8));
            assertNotNull(reader.readLine());
            CompletableFuture<JsonElement> pendingCall = startPendingCall(first);
            server.close();
            assertNull(reader.readLine());
            awaitDisconnected(first, pendingCall);
            assertFalse(server.hasActiveClient());
            awaitLog("Direct RPC client disconnected:");
        }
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
        synchronized (messages) {
            while (true) {
                // Preserve unmatched messages: old-session closure and new-session
                // activation can be logged in either order by different threads.
                var iterator = messages.iterator();
                while (iterator.hasNext()) {
                    String message = iterator.next();
                    if (message.startsWith(prefix)) {
                        iterator.remove();
                        return message;
                    }
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new AssertionError("Missing log: " + prefix);
                }
                TimeUnit.NANOSECONDS.timedWait(messages, remaining);
            }
        }
    }

    private CompletableFuture<JsonElement> startPendingCall(DirectRpcClient client) throws Exception {
        CompletableFuture<JsonElement> call = client.call("waitForDisconnect", new JsonObject(), Duration.ofSeconds(30));
        pendingCallReceived.get(2, TimeUnit.SECONDS);
        return call;
    }

    private static void awaitDisconnected(DirectRpcClient client, CompletableFuture<JsonElement> pendingCall) {
        ExecutionException error = assertThrows(ExecutionException.class, () -> pendingCall.get(2, TimeUnit.SECONDS));
        RpcRemoteException cause = assertInstanceOf(RpcRemoteException.class, error.getCause());
        assertEquals(RpcProtocol.ERROR_TRANSPORT_CLOSED, cause.getCode());
        assertFalse(client.isOpen(), "Superseded or stopped client must observe socket closure");
    }
}
