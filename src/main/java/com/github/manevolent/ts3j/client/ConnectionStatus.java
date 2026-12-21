package com.github.manevolent.ts3j.client;

public enum ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    RECONNECTING,
    CONNECTED_NO_CHANNEL,
    CONNECTED_IN_CHANNEL,
    ERROR
}
