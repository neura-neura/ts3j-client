# ts3j-client 1.0.19

- Detect dropped voice connections and show a reconnecting state. Retry
  automatically when the network returns and restore the previous channel
  when the server permits it, including the local mute and away settings.
  Disconnecting manually cancels automatic retries.
- Synchronize the shared voice-session timer over HTTP. Suppress legacy timer
  messages, including entries previously saved in local channel chat history.
- Remember each person's custom playback volume locally across client ID
  changes, reconnects and application restarts.
- Update microphone mute, speaker mute and away controls immediately. Rapid
  toggles produce immediate feedback while pending server changes are combined;
  a rejected request restores the confirmed state.
- Preload the 14 bundled WAV sounds for direct playback. Each new local feedback
  sound interrupts the previous one, and superseded sounds are discarded.
  Dynamic announcements still use speech synthesis for names and channels.

## Upgrade notes

For the shared timer, use the HTTP-compatible
[ts3j-session-timer service](https://github.com/neura-neura/ts3j-session-timer)
introduced alongside version 1.0.17. The read-only `/session` endpoint uses
TCP port **10082** on the TeamSpeak host and should be accessible on your
LAN or VPN.

The Windows installer includes Java. The Apple Silicon macOS DMG is built by
GitHub Actions and attached to this release.

## Validation

The Windows build passed its automated tests, including transport-loss
notifications, volume persistence, rapid local control transitions and
interruptible sound playback. The fixed WAV resources are included in the build.
A live call between two computers is still needed to exercise network recovery
and perceived audio latency end to end.
