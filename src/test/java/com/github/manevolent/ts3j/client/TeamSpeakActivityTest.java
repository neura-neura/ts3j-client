package com.github.manevolent.ts3j.client;

import com.github.manevolent.ts3j.event.ClientJoinEvent;
import com.github.manevolent.ts3j.event.ClientLeaveEvent;
import com.github.manevolent.ts3j.event.ClientUpdatedEvent;
import com.github.manevolent.ts3j.protocol.socket.client.LocalTeamspeakClientSocket;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class TeamSpeakActivityTest {
    @Test
    public void remoteJoinAndLeaveInTheCurrentChannelBecomeActivities() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-08-21T12:00:00Z"), ZoneOffset.UTC);
        TeamSpeakGateway gateway = new TeamSpeakGateway(
                new VoiceSessionCoordinator(new InMemoryVoiceSessionRepository(), clock), clock,
                new InMemoryChannelChatRepository());
        List<TeamSpeakActivity> activities = new ArrayList<>();
        gateway.addActivityListener(activities::add);
        setInt(gateway, "currentChannelId", 42);
        try {
            Map<String, String> joined = clientMap(7, 42, "neura2");
            gateway.onClientJoin(new ClientJoinEvent(joined));
            gateway.onClientLeave(new ClientLeaveEvent(joined));

            assertEquals(2, activities.size());
            assertEquals(TeamSpeakActivity.Type.CLIENT_JOINED_CURRENT_CHANNEL,
                    activities.get(0).getType());
            assertEquals(TeamSpeakActivity.Type.CLIENT_LEFT_CURRENT_CHANNEL,
                    activities.get(1).getType());
        } finally {
            gateway.close();
        }
    }

    @Test
    public void serverQueryClientsAreNotRenderedOrCountedAsVoiceUsers() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-08-21T12:00:00Z"), ZoneOffset.UTC);
        TeamSpeakGateway gateway = new TeamSpeakGateway(
                new VoiceSessionCoordinator(new InMemoryVoiceSessionRepository(), clock), clock,
                new InMemoryChannelChatRepository());
        try {
            Map<String, String> query = clientMap(7, 42, "neura1");
            query.put("client_type", "1");
            gateway.onClientJoin(new ClientJoinEvent(query));

            assertFalse(gateway.snapshot().getClients().containsKey(7));
            assertTrue(gateway.snapshot().getSessions().getSessions().isEmpty());

            // A later move event may omit client_type; the remembered query id
            // must still be ignored until its leave event arrives.
            Map<String, String> moved = new HashMap<>();
            moved.put("clid", "7");
            moved.put("ctid", "43");
            gateway.onClientMoved(new com.github.manevolent.ts3j.event.ClientMovedEvent(moved));
            assertFalse(gateway.snapshot().getClients().containsKey(7));

            gateway.onClientLeave(new ClientLeaveEvent(query));
            gateway.onClientJoin(new ClientJoinEvent(clientMap(7, 42, "aruen")));
            assertTrue(gateway.snapshot().getClients().containsKey(7));
        } finally {
            gateway.close();
        }
    }

    @Test
    public void authoritativeConnectionDoesNotShowAProvisionalLocalTimer() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-08-21T12:00:00Z"), ZoneOffset.UTC);
        TeamSpeakGateway gateway = new TeamSpeakGateway(
                new VoiceSessionCoordinator(new InMemoryVoiceSessionRepository(), clock), clock,
                new InMemoryChannelChatRepository());
        setField(gateway, "config", new ConnectionConfig("server", 9987, "", "neura", null));
        setField(gateway, "serverAuthorityEnabled", true);
        try {
            gateway.onClientJoin(new ClientJoinEvent(clientMap(7, 42, "neura")));

            VoiceRoomSession session = gateway.snapshot().getSessions()
                    .get(new SessionKey("server:9987", 42));
            assertNotNull(session);
            assertFalse(session.isStartKnown());
            assertTrue(session.containsUser(7));
        } finally {
            gateway.close();
        }
    }

    @Test
    public void localMuteTransitionIsReportedOnlyWhenTheFlagChanges() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-08-21T12:00:00Z"), ZoneOffset.UTC);
        TeamSpeakGateway gateway = new TeamSpeakGateway(
                new VoiceSessionCoordinator(new InMemoryVoiceSessionRepository(), clock), clock,
                new InMemoryChannelChatRepository());
        List<TeamSpeakActivity> activities = new ArrayList<>();
        gateway.addActivityListener(activities::add);
        LocalTeamspeakClientSocket socket = new LocalTeamspeakClientSocket();
        socket.setClientId(7);
        setField(gateway, "socket", socket);
        try {
            gateway.onClientJoin(new ClientJoinEvent(clientMap(7, 42, "neura")));
            Map<String, String> changed = new HashMap<>();
            changed.put("clid", "7");
            changed.put("client_input_muted", "1");
            gateway.onClientChanged(new ClientUpdatedEvent(changed));
            gateway.onClientChanged(new ClientUpdatedEvent(changed));

            assertEquals(1, activities.size());
            assertEquals(TeamSpeakActivity.Type.MICROPHONE_MUTED, activities.get(0).getType());
            assertTrue(gateway.snapshot().getClients().get(7).isInputMuted());
        } finally {
            gateway.close();
        }
    }

    @Test
    public void outboundChatActivityIsNotDeduplicatedAcrossQuickSends() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-08-21T12:00:00Z"), ZoneOffset.UTC);
        TeamSpeakGateway gateway = new TeamSpeakGateway(
                new VoiceSessionCoordinator(new InMemoryVoiceSessionRepository(), clock), clock,
                new InMemoryChannelChatRepository());
        List<TeamSpeakActivity> activities = new ArrayList<>();
        gateway.addActivityListener(activities::add);
        Method emitActivity = TeamSpeakGateway.class.getDeclaredMethod(
                "emitActivity", TeamSpeakActivity.class);
        emitActivity.setAccessible(true);
        TeamSpeakActivity sent = new TeamSpeakActivity(TeamSpeakActivity.Type.CHAT_SENT,
                "neura", "", "General", "server");
        try {
            emitActivity.invoke(gateway, sent);
            emitActivity.invoke(gateway, sent);

            assertEquals(2, activities.size());
            assertEquals(TeamSpeakActivity.Type.CHAT_SENT, activities.get(0).getType());
            assertEquals(TeamSpeakActivity.Type.CHAT_SENT, activities.get(1).getType());
        } finally {
            gateway.close();
        }
    }

    @Test
    public void rapidMuteClicksGiveImmediateFeedbackAndCoalescePendingServerUpdates() throws Exception {
        TeamSpeakGateway gateway = new TeamSpeakGateway(
                new VoiceSessionCoordinator(new InMemoryVoiceSessionRepository()), Clock.systemUTC(),
                new InMemoryChannelChatRepository());
        CountDownLatch commandStarted = new CountDownLatch(1);
        CountDownLatch finishCommand = new CountDownLatch(1);
        List<Boolean> serverValues = new ArrayList<>();
        LocalTeamspeakClientSocket socket = new LocalTeamspeakClientSocket() {
            @Override public void setInputMuted(boolean muted) throws InterruptedException {
                serverValues.add(muted);
                commandStarted.countDown();
                finishCommand.await(2, TimeUnit.SECONDS);
                Map<String, String> echo = new HashMap<>();
                echo.put("clid", "7");
                echo.put("client_input_muted", muted ? "1" : "0");
                gateway.onClientChanged(new ClientUpdatedEvent(echo));
            }
        };
        socket.setClientId(7);
        setField(gateway, "socket", socket);
        setField(gateway, "status", ConnectionStatus.CONNECTED_IN_CHANNEL);
        gateway.onClientJoin(new ClientJoinEvent(clientMap(7, 42, "local")));
        List<TeamSpeakActivity> activities = new ArrayList<>();
        gateway.addActivityListener(activities::add);
        try {
            gateway.toggleMicrophoneMute();
            assertTrue(gateway.snapshot().getClients().get(7).isInputMuted());
            assertTrue(commandStarted.await(2, TimeUnit.SECONDS));
            gateway.toggleMicrophoneMute();
            assertFalse(gateway.snapshot().getClients().get(7).isInputMuted());
            gateway.toggleMicrophoneMute();
            assertTrue(gateway.snapshot().getClients().get(7).isInputMuted());
            gateway.toggleMicrophoneMute();
            assertFalse(gateway.snapshot().getClients().get(7).isInputMuted());
            assertEquals(4, activities.size());
            assertEquals(TeamSpeakActivity.Type.MICROPHONE_MUTED, activities.get(0).getType());
            assertEquals(TeamSpeakActivity.Type.MICROPHONE_UNMUTED, activities.get(1).getType());
            assertEquals(TeamSpeakActivity.Type.MICROPHONE_MUTED, activities.get(2).getType());
            assertEquals(TeamSpeakActivity.Type.MICROPHONE_UNMUTED, activities.get(3).getType());
            finishCommand.countDown();
            Field io = TeamSpeakGateway.class.getDeclaredField("ioExecutor");
            io.setAccessible(true);
            ((ExecutorService) io.get(gateway)).submit(() -> { }).get(2, TimeUnit.SECONDS);
            assertEquals(java.util.Arrays.asList(true, false), serverValues);
            assertEquals(4, activities.size());
            assertFalse(gateway.snapshot().getClients().get(7).isInputMuted());
        } finally {
            finishCommand.countDown();
            gateway.close();
        }
    }

    private static Map<String, String> clientMap(int id, int channelId, String nickname) {
        Map<String, String> map = new HashMap<>();
        map.put("clid", Integer.toString(id));
        map.put("cid", Integer.toString(channelId));
        map.put("ctid", Integer.toString(channelId));
        map.put("cfid", Integer.toString(channelId));
        map.put("client_nickname", nickname);
        map.put("client_type", "0");
        map.put("client_input_muted", "0");
        map.put("client_output_muted", "0");
        map.put("client_away", "0");
        return map;
    }

    private static void setInt(Object target, String name, int value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.setInt(target, value);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
