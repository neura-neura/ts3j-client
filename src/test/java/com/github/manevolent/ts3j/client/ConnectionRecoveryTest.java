package com.github.manevolent.ts3j.client;

import com.github.manevolent.ts3j.event.DisconnectedEvent;
import com.github.manevolent.ts3j.event.TS3Listener;
import com.github.manevolent.ts3j.protocol.client.ClientConnectionState;
import com.github.manevolent.ts3j.protocol.socket.client.LocalTeamspeakClientSocket;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.prefs.Preferences;
import java.util.UUID;

import static org.junit.Assert.*;

public class ConnectionRecoveryTest {
    @Test
    public void transportStateLossNotifiesListenersWithoutServerLeavePacket() throws Exception {
        LocalTeamspeakClientSocket socket = new LocalTeamspeakClientSocket();
        CountDownLatch disconnected = new CountDownLatch(1);
        AtomicReference<DisconnectedEvent> received = new AtomicReference<>();
        socket.addListener(new TS3Listener() {
            @Override public void onDisconnected(DisconnectedEvent event) {
                received.set(event);
                disconnected.countDown();
            }
        });
        try {
            socket.setState(ClientConnectionState.CONNECTED);
            socket.setClientId(42);
            socket.setState(ClientConnectionState.DISCONNECTED);
            assertTrue(disconnected.await(2, TimeUnit.SECONDS));
            assertEquals(-1, received.get().getReasonId());
            assertEquals("42", received.get().getMap().get("clid"));
        } finally {
            socket.close();
        }
    }

    @Test
    public void volumesSurviveNewClientIdsAndIncompleteIdentityNotifications() throws Exception {
        Preferences preferences = Preferences.userRoot().node("ts3j-test-" + UUID.randomUUID());
        try {
            ClientVolumeStore store = new ClientVolumeStore(preferences);
            ClientView original = new ClientView(10, 1, "Friend", "unique-id", 0, false, false, false);
            ClientView rejoined = new ClientView(11, 1, "Friend", "", 0, false, false, false);
            ClientView resolved = new ClientView(11, 1, "Friend", "unique-id", 0, false, false, false);
            store.set("server", original, 20.0);
            store = new ClientVolumeStore(preferences);
            assertEquals(20.0, store.get("server", rejoined), 0.0);
            assertEquals(20.0, store.get("server", resolved), 0.0);
            store.set("server", rejoined, -10.0);
            assertEquals(-10.0, store.get("server", resolved), 0.0);
            store.set("server", resolved, 0.0);
            assertEquals(0.0, store.get("server", rejoined), 0.0);
            assertEquals(0.0, store.get("other-server", original), 0.0);
        } finally {
            preferences.removeNode();
            preferences.flush();
        }
    }
}
