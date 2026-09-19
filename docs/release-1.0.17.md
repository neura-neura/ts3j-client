# ts3j-client 1.0.17

- Replace recurring timer chat messages with a read-only HTTP connection to the
  companion service. Official TeamSpeak clients no longer receive timer chat
  messages or repeated notification sounds.
- Keep the shared session start stable across repeated polls and restore it
  after leaving and rejoining. Compensate for workstation clock differences
  and approximate network round-trip delay.
- Move audio device opening and closing off the JavaFX thread. Device changes
  no longer block the application window, and an old capture worker cannot
  clear the readiness of its replacement.
- Capture audio in 20 ms frames to match the voice transmitter. Remove the
  repeated per-frame waveform ramp that could introduce a 50 Hz artifact, and
  keep playback running with bounded rebuffering during gaps.
- Limit boosted voice peaks with headroom and gradual gain recovery instead
  of hard clipping at high per-user volume settings such as +20 dB.
- Keep user volume context menus open while new snapshots arrive.

## Upgrade notes

Update all desktop clients and the companion
[ts3j-session-timer service](https://github.com/neura-neura/ts3j-session-timer).
The new service uses TCP **10082** on the TeamSpeak host, reachable on your
LAN/VPN, with the read-only `/session` endpoint. Older desktop clients using
chat markers must be updated. The timer continues to be owned by the server;
it resets only when the last real user leaves.

The Windows installer includes Java. The Apple Silicon macOS DMG is built by
GitHub Actions and attached to this release.

## Validation

Client tests cover shared HTTP state across clock differences, repeated reads,
rejoining, and gain headroom. Service integration tests exercise ServerQuery
reconciliation and HTTP delivery while asserting that no chat messages are sent.
Windows UI checks cover the context menu, device switching and live input meter.
Audio quality across two physical computers still depends on their devices and
network; a listening test on the user's Windows/Mac pair remains useful.
