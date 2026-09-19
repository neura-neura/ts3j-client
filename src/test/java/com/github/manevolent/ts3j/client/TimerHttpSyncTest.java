package com.github.manevolent.ts3j.client;

import org.junit.Test;
import java.time.*;
import java.util.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import com.sun.net.httpserver.HttpServer;
import com.github.manevolent.ts3j.protocol.socket.client.LocalTeamspeakClientSocket;
import static org.junit.Assert.*;

public class TimerHttpSyncTest {
    @Test public void twoClocksRejoinAndRepeatedResponsesKeepSameElapsedTime() throws Exception {
        String serverId = "127.0.0.1:9987";
        Instant start = Instant.parse("2026-09-19T10:00:00Z");
        Instant now = start.plusSeconds(28800);
        String marker = "ts3j-server-session-v1|" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(serverId.getBytes(StandardCharsets.UTF_8)) + "|1|test-session|" + start + "|" + now;
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/session", exchange -> {
            byte[] bytes = marker.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (java.io.OutputStream out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        System.setProperty("timer.http.port", String.valueOf(server.getAddress().getPort()));
        try {
            for (int skew : new int[]{0, 3}) {
                Clock clock = Clock.fixed(now.plusSeconds(skew), ZoneOffset.UTC);
                VoiceSessionCoordinator coordinator = new VoiceSessionCoordinator(new InMemoryVoiceSessionRepository(), clock);
                TeamSpeakGateway gateway = new TeamSpeakGateway(coordinator, clock, new InMemoryChannelChatRepository());
                try {
                    field(gateway, "config", new ConnectionConfig("127.0.0.1", 9987, "", "test", null));
                    field(gateway, "socket", new LocalTeamspeakClientSocket());
                    field(gateway, "serverAuthorityEnabled", true);
                    field(gateway, "status", ConnectionStatus.CONNECTED_IN_CHANNEL);
                    Map<Integer, Collection<Integer>> occupied = new HashMap<>();
                    occupied.put(1, Arrays.asList(1, 2));
                    coordinator.reconcile(serverId, occupied, clock.instant(), "initial", 0);
                    poll(gateway);
                    Instant adopted = coordinator.snapshot().get(new SessionKey(serverId, 1)).getVoiceSessionStart();
                    assertNotNull(adopted);
                    assertEquals(28800, Duration.between(adopted, clock.instant()).getSeconds(), 1);
                    poll(gateway);
                    assertEquals(adopted, coordinator.snapshot().get(new SessionKey(serverId, 1)).getVoiceSessionStart());
                    coordinator.reconcile(serverId, Collections.emptyMap(), clock.instant(), "leave", 0);
                    coordinator.reconcile(serverId, occupied, clock.instant(), "rejoin", 0);
                    poll(gateway);
                    assertTrue(coordinator.snapshot().get(new SessionKey(serverId, 1)).isStartKnown());
                } finally { gateway.close(); }
            }
        } finally { server.stop(0); System.clearProperty("timer.http.port"); }
    }
    private static void field(Object object, String name, Object value) throws Exception {
        java.lang.reflect.Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true); field.set(object, value);
    }
    private static void poll(TeamSpeakGateway gateway) throws Exception {
        java.lang.reflect.Method method = TeamSpeakGateway.class.getDeclaredMethod("pollTimerService");
        method.setAccessible(true); method.invoke(gateway);
    }
}
