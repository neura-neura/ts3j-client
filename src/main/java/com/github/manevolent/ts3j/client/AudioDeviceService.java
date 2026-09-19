package com.github.manevolent.ts3j.client;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.Line;
import javax.sound.sampled.Mixer;
import javax.sound.sampled.SourceDataLine;
import javax.sound.sampled.TargetDataLine;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.function.Consumer;

/**
 * Java Sound bridge for the TeamSpeak voice transport. It owns the selected
 * devices, exposes fixed 48 kHz mono PCM frames for the Opus microphone and
 * consumes decoded PCM frames from incoming TeamSpeak voice packets. The
 * protocol/codec adapter lives in {@link TeamSpeakAudioBridge}; this class
 * remains responsible only for hardware I/O and level meters.
 */
final class AudioDeviceService implements AutoCloseable {
    private static final float[] SAMPLE_RATES = {48000.0F, 44100.0F, 16000.0F};
    private static final float[] PLAYBACK_SAMPLE_RATES = {48000.0F, 44100.0F};
    static final float VOICE_SAMPLE_RATE = 48000.0F;
    static final int VOICE_FRAME_SAMPLES = 960; // 20 ms at 48 kHz
    static final int VOICE_FRAME_BYTES = VOICE_FRAME_SAMPLES * 2;
    private static final int PLAYBACK_QUEUE_CAPACITY_PER_SOURCE = 8;
    private static final int PLAYBACK_PREBUFFER_FRAMES = 3;
    private static final int PLAYBACK_INPUT_CAPACITY = 128;
    private static final int PLAYBACK_BOUNDARY_RAMP_SAMPLES = 96; // 2 ms at 48 kHz
    /** RMS level at which the tray indicator turns on immediately. */
    static final double VOICE_ON_THRESHOLD = VoiceActivityDetector.ON_THRESHOLD;

    private final Object captureLock = new Object();
    private final java.util.concurrent.ExecutorService deviceChanges =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "ts3j-audio-device-changes");
                thread.setDaemon(true);
                return thread;
            });
    private volatile String captureDeviceId;
    private volatile String playbackDeviceId;
    private volatile boolean running;
    private volatile TargetDataLine captureLine;
    private volatile SourceDataLine playbackLine;
    private volatile Thread captureThread;
    private volatile Thread playbackThread;
    private volatile Thread testToneThread;
    private volatile double captureLevel;
    private volatile double outputLevel;
    private volatile boolean voiceCaptureReady;
    private volatile long playbackQueueEpoch;
    private final BlockingQueue<byte[]> captureFrames = new ArrayBlockingQueue<>(8);
    /**
     * Incoming decoded frames are kept separate from the hardware writer.
     * The writer drains one frame per source every 20 ms and mixes those
     * frames. This prevents two speakers from being played sequentially and
     * gives short network bursts a small, bounded jitter cushion.
     */
    private final BlockingQueue<PlaybackFrame> playbackFrames =
            new ArrayBlockingQueue<>(PLAYBACK_INPUT_CAPACITY);
    private final VoiceActivityDetector voiceActivityDetector = new VoiceActivityDetector();
    private volatile Consumer<Double> captureLevelListener = level -> { };
    private volatile Consumer<Double> outputLevelListener = level -> { };

    AudioDeviceService(String captureDeviceId, String playbackDeviceId) {
        this.captureDeviceId = normalize(captureDeviceId);
        this.playbackDeviceId = normalize(playbackDeviceId);
    }

    void setCaptureLevelListener(Consumer<Double> listener) {
        captureLevelListener = listener == null ? level -> { } : listener;
    }

    void setOutputLevelListener(Consumer<Double> listener) {
        outputLevelListener = listener == null ? level -> { } : listener;
    }

    String getCaptureDeviceId() { return captureDeviceId; }
    String getPlaybackDeviceId() { return playbackDeviceId; }
    double getCaptureLevel() { return captureLevel; }
    double getOutputLevel() { return outputLevel; }

    boolean isVoiceCaptureReady() { return voiceCaptureReady; }

    byte[] pollCaptureFrame() {
        return captureFrames.poll();
    }

    void clearCaptureFrames() {
        captureFrames.clear();
    }

    void clearPlaybackFrames() {
        playbackFrames.clear();
        playbackQueueEpoch++;
    }

    void enqueuePlaybackFrame(byte[] pcm) {
        enqueuePlaybackFrame(-1, pcm);
    }

    void enqueuePlaybackFrame(int sourceId, byte[] pcm) {
        if (pcm == null || pcm.length == 0 || !running) return;
        byte[] frame = new byte[VOICE_FRAME_BYTES];
        System.arraycopy(pcm, 0, frame, 0, Math.min(pcm.length, frame.length));
        PlaybackFrame incoming = new PlaybackFrame(sourceId, frame);
        if (!playbackFrames.offer(incoming)) {
            // Preserve the newest audio. Keeping old packets would increase
            // latency until the user hears stale speech.
            playbackFrames.poll();
            playbackFrames.offer(incoming);
        }
    }

    boolean isVoiceDetected() {
        return voiceActivityDetector.isActive();
    }

    void start() {
        if (running) return;
        running = true;
        deviceChanges.execute(this::restartCapture);
        startPlayback();
    }

    void setCaptureDeviceId(String id) {
        if (normalize(id).equals(captureDeviceId)) return;
        captureDeviceId = normalize(id);
        clearCaptureFrames();
        if (running) deviceChanges.execute(this::restartCapture);
    }

    void setPlaybackDeviceId(String id) {
        if (normalize(id).equals(playbackDeviceId)) return;
        playbackDeviceId = normalize(id);
        if (running) deviceChanges.execute(this::restartPlayback);
    }

    void playTestTone() {
        playTestTone(playbackDeviceId);
    }

    void playTestTone(String deviceId) {
        if (!running) return;
        Thread previous = testToneThread;
        if (previous != null) previous.interrupt();
        String selected = normalize(deviceId);
        if (!selected.isEmpty() && !selected.equals(playbackDeviceId)) {
            playbackDeviceId = selected;
            deviceChanges.execute(this::restartPlayback);
        }
        Thread next = new Thread(this::playTone, "ts3j-client-audio-test");
        next.setDaemon(true);
        testToneThread = next;
        next.start();
    }

    private void restartCapture() {
        synchronized (captureLock) {
            closeCaptureLine();
            if (!running) return;
            final TargetDataLine line = openCaptureLine(captureDeviceId);
            if (line == null) {
                voiceCaptureReady = false;
                publishCapture(0.0D);
                return;
            }
            captureLine = line;
            voiceCaptureReady = supportedSampleRate(line.getFormat().getSampleRate());
            Thread next = new Thread(() -> captureLoop(line), "ts3j-client-microphone-meter");
            next.setDaemon(true);
            captureThread = next;
            next.start();
        }
    }

    private void captureLoop(TargetDataLine line) {
        // Keep the attack responsive for short words while the state
        // hysteresis below prevents the extra samples from flashing the tray.
        int sourceFrameBytes = Math.max(2, Math.round(
                line.getFormat().getSampleRate() * VOICE_FRAME_SAMPLES / VOICE_SAMPLE_RATE) * 2);
        byte[] buffer = new byte[sourceFrameBytes];
        byte[] frame = new byte[sourceFrameBytes];
        int frameFill = 0;
        try {
            while (running && captureLine == line && !Thread.currentThread().isInterrupted()) {
                int read = line.read(buffer, 0, buffer.length);
                if (read <= 0) continue;
                publishCapture(computeRms(buffer, read));
                if (!voiceCaptureReady) continue;
                int offset = 0;
                while (offset < read) {
                    int copy = Math.min(read - offset, frame.length - frameFill);
                    System.arraycopy(buffer, offset, frame, frameFill, copy);
                    offset += copy;
                    frameFill += copy;
                    if (frameFill == frame.length) {
                        byte[] ready = resamplePcm(frame, line.getFormat().getSampleRate(), VOICE_SAMPLE_RATE);
                        if (!captureFrames.offer(ready)) {
                            captureFrames.poll();
                            captureFrames.offer(ready);
                        }
                        frameFill = 0;
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // A device can disappear while the user changes Windows audio settings.
        } finally {
            if (captureLine == line) {
                captureLine = null;
                try { line.stop(); } catch (Exception ignored) { }
                try { line.close(); } catch (Exception ignored) { }
                voiceCaptureReady = false;
                publishCapture(0.0D);
            }
        }
    }

    private void playTone() {
        try {
            // The normal playback loop owns the hardware line. Enqueue the
            // test signal so it follows the same selected device and level
            // meter as decoded TeamSpeak audio.
            int sampleRate = (int) VOICE_SAMPLE_RATE;
            int totalSamples = sampleRate / 2;
            byte[] buffer = new byte[VOICE_FRAME_BYTES];
            int sample = 0;
            while (sample < totalSamples && !Thread.currentThread().isInterrupted()) {
                int samplesInBuffer = Math.min(buffer.length / 2, totalSamples - sample);
                for (int i = 0; i < samplesInBuffer; i++, sample++) {
                    double envelope = Math.min(1.0D, Math.min(sample / 800.0D,
                            (totalSamples - sample) / 1800.0D));
                    short value = (short) (Math.sin(2.0D * Math.PI * 440.0D * sample / sampleRate)
                            * 12000.0D * envelope);
                    buffer[i * 2] = (byte) (value & 0xff);
                    buffer[i * 2 + 1] = (byte) ((value >>> 8) & 0xff);
                }
                enqueuePlaybackFrame(Arrays.copyOf(buffer, samplesInBuffer * 2));
                try { Thread.sleep(20L); } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } catch (RuntimeException ignored) {
            // A playback device can disappear between enumeration and opening.
        } finally {
            if (testToneThread == Thread.currentThread()) testToneThread = null;
        }
    }

    private void startPlayback() {
        if (playbackThread != null && playbackThread.isAlive()) return;
        Thread next = new Thread(this::playbackLoop, "ts3j-client-playback");
        next.setDaemon(true);
        playbackThread = next;
        next.start();
    }

    private void restartPlayback() {
        SourceDataLine line = playbackLine;
        playbackLine = null;
        clearPlaybackFrames();
        if (line != null) {
            try { line.stop(); } catch (Exception ignored) { }
            try { line.close(); } catch (Exception ignored) { }
        }
    }

    private void playbackLoop() {
        while (running && !Thread.currentThread().isInterrupted()) {
            String requestedDevice = playbackDeviceId;
            SourceDataLine line = openPlaybackLine(requestedDevice);
            if (line == null) {
                publishOutput(0.0D);
                try { Thread.sleep(250L); } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
                continue;
            }
            playbackLine = line;
            if (!running || !requestedDevice.equals(playbackDeviceId)) {
                line.close();
                if (playbackLine == line) playbackLine = null;
                continue;
            }
            Map<Integer, Deque<byte[]>> pendingBySource = new HashMap<>();
            boolean primed = false;
            long queueEpoch = playbackQueueEpoch;
            short previousPlaybackSample = 0;
            boolean hasPreviousPlaybackSample = false;
            boolean wasSilence = true;
            long bufferingSince = 0;
            byte[] silence = new byte[VOICE_FRAME_BYTES];
            try {
                while (running && playbackLine == line && !Thread.currentThread().isInterrupted()) {
                    if (queueEpoch != playbackQueueEpoch) {
                        pendingBySource.clear();
                        primed = false;
                        previousPlaybackSample = 0;
                        hasPreviousPlaybackSample = false;
                        queueEpoch = playbackQueueEpoch;
                    }
                    drainPlaybackFrames(pendingBySource);
                    int pending = pendingFrameCount(pendingBySource);
                    if (pending > 0 && bufferingSince == 0) bufferingSince = System.nanoTime();
                    if (!primed && pending < PLAYBACK_PREBUFFER_FRAMES
                            && (pending == 0 || System.nanoTime() - bufferingSince < 60000000L)) {
                        // Keep the hardware clock running while buffering; sleeping
                        // here drains its buffer and causes another burst/underrun.
                        byte[] quiet = resamplePcm(silence, VOICE_SAMPLE_RATE,
                                line.getFormat().getSampleRate());
                        line.write(quiet, 0, quiet.length);
                        publishOutput(0.0D);
                        continue;
                    }
                    primed = true;
                    bufferingSince = 0;
                    byte[] pcm = mixNextPlaybackFrame(pendingBySource);
                    boolean isSilence = pcm == null;
                    if (isSilence) { pcm = silence; primed = false; }
                    // Continuous PCM already has a continuous waveform. Ramping every
                    // frame amplitude-modulates speech at 50 Hz. Fade only at gaps.
                    if (isSilence != wasSilence || !hasPreviousPlaybackSample) {
                        pcm = smoothPcmBoundary(pcm, previousPlaybackSample, hasPreviousPlaybackSample);
                    }
                    wasSilence = isSilence;
                    previousPlaybackSample = readSample(pcm, VOICE_FRAME_SAMPLES - 1);
                    hasPreviousPlaybackSample = true;
                    byte[] output = resamplePcm(pcm, VOICE_SAMPLE_RATE,
                            line.getFormat().getSampleRate());
                    line.write(output, 0, output.length);
                    publishOutput(computeRms(output, output.length));
                }
            } catch (RuntimeException ignored) {
                // Retry after a device disappears or is reconfigured.
            } finally {
                if (playbackLine == line) playbackLine = null;
                try { line.stop(); } catch (Exception ignored) { }
                try { line.close(); } catch (Exception ignored) { }
                publishOutput(0.0D);
            }
        }
    }

    private TargetDataLine openCaptureLine(String deviceId) {
        for (Mixer mixer : candidateMixers(deviceId, true)) {
            for (float sampleRate : SAMPLE_RATES) {
                AudioFormat format = pcmFormat(sampleRate);
                try {
                    DataLine.Info info = new DataLine.Info(TargetDataLine.class, format);
                    if (!mixer.isLineSupported(info)) continue;
                    TargetDataLine line = (TargetDataLine) mixer.getLine(info);
                    line.open(format);
                    line.start();
                    return line;
                } catch (Exception ignored) {
                    // Try the next format or mixer.
                }
            }
        }
        return null;
    }

    private SourceDataLine openPlaybackLine(String deviceId) {
        for (Mixer mixer : candidateMixers(deviceId, false)) {
            for (float sampleRate : PLAYBACK_SAMPLE_RATES) {
                AudioFormat format = pcmFormat(sampleRate);
                try {
                    DataLine.Info info = new DataLine.Info(SourceDataLine.class, format);
                    if (!mixer.isLineSupported(info)) continue;
                    SourceDataLine line = (SourceDataLine) mixer.getLine(info);
                    int bufferBytes = Math.max(VOICE_FRAME_BYTES * 4,
                            Math.round(format.getSampleRate() * 0.08F) * format.getFrameSize());
                    line.open(format, bufferBytes);
                    line.start();
                    return line;
                } catch (Exception ignored) {
                    // Try the next format or mixer.
                }
            }
        }
        return null;
    }

    private static List<Mixer> candidateMixers(String deviceId, boolean capture) {
        List<Mixer> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String selected = normalize(deviceId);
        if (selected.isEmpty()) {
            try {
                addMixer(result, seen, AudioSystem.getMixer(null), capture);
            } catch (Exception ignored) { }
        }
        for (Mixer.Info info : AudioSystem.getMixerInfo()) {
            if (!selected.isEmpty() && !deviceKey(info).equals(selected)) continue;
            try {
                addMixer(result, seen, AudioSystem.getMixer(info), capture);
            } catch (Exception ignored) { }
        }
        if (result.isEmpty() && !selected.isEmpty()) {
            for (Mixer.Info info : AudioSystem.getMixerInfo()) {
                try { addMixer(result, seen, AudioSystem.getMixer(info), capture); }
                catch (Exception ignored) { }
            }
        }
        return result;
    }

    private static void addMixer(List<Mixer> target, Set<String> seen, Mixer mixer, boolean capture) {
        if (mixer == null) return;
        String key = deviceKey(mixer.getMixerInfo());
        if (!seen.add(key)) return;
        Line.Info[] infos = capture ? mixer.getTargetLineInfo() : mixer.getSourceLineInfo();
        if (infos != null && infos.length > 0) target.add(mixer);
    }

    static List<AudioDevice> listCaptureDevices() {
        return listDevices(true);
    }

    static List<AudioDevice> listPlaybackDevices() {
        return listDevices(false);
    }

    private static List<AudioDevice> listDevices(boolean capture) {
        List<AudioDevice> result = new ArrayList<>();
        result.add(new AudioDevice("", "Default", true));
        Set<String> seen = new HashSet<>();
        for (Mixer.Info info : AudioSystem.getMixerInfo()) {
            try {
                Mixer mixer = AudioSystem.getMixer(info);
                Line.Info[] lines = capture ? mixer.getTargetLineInfo() : mixer.getSourceLineInfo();
                if (lines == null || lines.length == 0) continue;
                String id = deviceKey(info);
                if (!seen.add(id)) continue;
                result.add(new AudioDevice(id, info.getName(), false));
            } catch (Exception ignored) {
                // Some Windows virtual devices advertise a line but cannot be opened.
            }
        }
        Collections.sort(result.subList(1, result.size()), Comparator.comparing(AudioDevice::getDisplayName,
                String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    private static AudioFormat pcmFormat(float sampleRate) {
        return new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, sampleRate, 16, 1,
                2, sampleRate, false);
    }

    private static boolean supportedSampleRate(float sampleRate) {
        for (float supported : SAMPLE_RATES) {
            if (Math.abs(sampleRate - supported) < 0.5F) return true;
        }
        return false;
    }

    /** Linear, mono, signed-16 little-endian resampling for device fallbacks. */
    static byte[] resamplePcm(byte[] pcm, float fromRate, float toRate) {
        if (pcm == null || pcm.length < 2) return new byte[0];
        if (Math.abs(fromRate - toRate) < 0.5F) return Arrays.copyOf(pcm, pcm.length);
        int inputSamples = pcm.length / 2;
        int outputSamples = Math.max(1, Math.round(inputSamples * toRate / fromRate));
        byte[] output = new byte[outputSamples * 2];
        for (int i = 0; i < outputSamples; i++) {
            // Each frame is resampled independently because Java Sound may
            // expose a 44.1 kHz device while TeamSpeak is fixed at 48 kHz.
            // Map both endpoints explicitly so the last source sample is not
            // skipped at every 20 ms boundary (the old ratio-only mapping
            // accumulated a fractional discontinuity and produced hiss/clicks).
            double source = outputSamples <= 1 ? 0.0D
                    : i * (inputSamples - 1.0D) / (outputSamples - 1.0D);
            int lower = Math.min(inputSamples - 1, (int) Math.floor(source));
            int upper = Math.min(inputSamples - 1, lower + 1);
            double fraction = source - lower;
            short lowerValue = readSample(pcm, lower);
            short upperValue = readSample(pcm, upper);
            int value = (int) Math.round(lowerValue + (upperValue - lowerValue) * fraction);
            short sample = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, value));
            output[i * 2] = (byte) (sample & 0xff);
            output[i * 2 + 1] = (byte) ((sample >>> 8) & 0xff);
        }
        return output;
    }

    private static short readSample(byte[] pcm, int sample) {
        int offset = sample * 2;
        return (short) ((pcm[offset] & 0xff) | (pcm[offset + 1] << 8));
    }

    static double computeRms(byte[] data, int length) {
        if (data == null || length < 2) return 0.0D;
        int safeLength = Math.min(length, data.length) - (Math.min(length, data.length) % 2);
        if (safeLength <= 0) return 0.0D;
        double sum = 0.0D;
        int samples = safeLength / 2;
        for (int i = 0; i < safeLength; i += 2) {
            int value = (short) ((data[i] & 0xff) | (data[i + 1] << 8));
            double normalized = value / 32768.0D;
            sum += normalized * normalized;
        }
        return Math.min(1.0D, Math.sqrt(sum / samples) * 2.2D);
    }

    private void drainPlaybackFrames(Map<Integer, Deque<byte[]>> pendingBySource) {
        PlaybackFrame incoming;
        while ((incoming = playbackFrames.poll()) != null) {
            Deque<byte[]> sourceFrames = pendingBySource.get(incoming.sourceId);
            if (sourceFrames == null) {
                sourceFrames = new ArrayDeque<>();
                pendingBySource.put(incoming.sourceId, sourceFrames);
            }
            if (sourceFrames.size() >= PLAYBACK_QUEUE_CAPACITY_PER_SOURCE) {
                sourceFrames.pollFirst();
            }
            sourceFrames.offerLast(incoming.pcm);
        }
    }

    private static int pendingFrameCount(Map<Integer, Deque<byte[]>> pendingBySource) {
        int count = 0;
        for (Deque<byte[]> frames : pendingBySource.values()) {
            if (frames != null) count += frames.size();
        }
        return count;
    }

    private static byte[] mixNextPlaybackFrame(Map<Integer, Deque<byte[]>> pendingBySource) {
        List<byte[]> frames = new ArrayList<>();
        List<Integer> emptySources = new ArrayList<>();
        for (Map.Entry<Integer, Deque<byte[]>> entry : pendingBySource.entrySet()) {
            Deque<byte[]> sourceFrames = entry.getValue();
            byte[] frame = sourceFrames == null ? null : sourceFrames.pollFirst();
            if (frame != null) frames.add(frame);
            if (sourceFrames == null || sourceFrames.isEmpty()) emptySources.add(entry.getKey());
        }
        for (Integer sourceId : emptySources) pendingBySource.remove(sourceId);
        return frames.isEmpty() ? null : mixPcmFrames(frames);
    }

    /** Headroom-preserving little-endian PCM mixer used by the playback loop. */
    static byte[] mixPcmFrames(List<byte[]> frames) {
        byte[] mixed = new byte[VOICE_FRAME_BYTES];
        if (frames == null || frames.isEmpty()) return mixed;
        int[] sums = new int[VOICE_FRAME_SAMPLES];
        int peak = 0;
        for (int sample = 0; sample < VOICE_FRAME_SAMPLES; sample++) {
            int sum = 0;
            for (byte[] frame : frames) {
                if (frame == null || frame.length < sample * 2 + 2) continue;
                sum += readSample(frame, sample);
            }
            sums[sample] = sum;
            peak = Math.max(peak, Math.abs(sum));
        }
        double scale = peak > Short.MAX_VALUE ? (double) Short.MAX_VALUE / peak : 1.0D;
        for (int sample = 0; sample < VOICE_FRAME_SAMPLES; sample++) {
            int value = (int) Math.round(sums[sample] * scale);
            value = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, value));
            mixed[sample * 2] = (byte) (value & 0xff);
            mixed[sample * 2 + 1] = (byte) ((value >>> 8) & 0xff);
        }
        return mixed;
    }

    /**
     * Crossfades the beginning of each 20 ms frame from the previous frame's
     * final sample. This removes the single-sample discontinuity that can
     * become an audible click when a packet is late, dropped, or replaced by
     * silence, without adding a noticeable conversational delay.
     */
    static byte[] smoothPcmBoundary(byte[] pcm, short previousSample,
                                    boolean hasPreviousSample) {
        byte[] smoothed = new byte[VOICE_FRAME_BYTES];
        if (pcm == null) return smoothed;
        System.arraycopy(pcm, 0, smoothed, 0, Math.min(pcm.length, smoothed.length));
        int rampSamples = Math.min(PLAYBACK_BOUNDARY_RAMP_SAMPLES, VOICE_FRAME_SAMPLES);
        int previous = hasPreviousSample ? previousSample : 0;
        for (int sample = 0; sample < rampSamples; sample++) {
            int current = readSample(smoothed, sample);
            double progress = (sample + 1.0D) / rampSamples;
            int value = (int) Math.round(previous + (current - previous) * progress);
            smoothed[sample * 2] = (byte) (value & 0xff);
            smoothed[sample * 2 + 1] = (byte) ((value >>> 8) & 0xff);
        }
        return smoothed;
    }

    private static String deviceKey(Mixer.Info info) {
        return info.getName() + "\u001f" + info.getVendor() + "\u001f"
                + info.getDescription() + "\u001f" + info.getVersion();
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }

    private void publishCapture(double value) {
        captureLevel = Math.max(0.0D, Math.min(1.0D, value));
        voiceActivityDetector.update(captureLevel, System.nanoTime());
        try { captureLevelListener.accept(captureLevel); } catch (RuntimeException ignored) { }
    }

    private void publishOutput(double value) {
        outputLevel = Math.max(0.0D, Math.min(1.0D, value));
        try { outputLevelListener.accept(outputLevel); } catch (RuntimeException ignored) { }
    }

    private static final class PlaybackFrame {
        private final int sourceId;
        private final byte[] pcm;

        private PlaybackFrame(int sourceId, byte[] pcm) {
            this.sourceId = sourceId;
            this.pcm = pcm;
        }
    }

    private void closeCaptureLine() {
        TargetDataLine line = captureLine;
        captureLine = null;
        Thread thread = captureThread;
        captureThread = null;
        if (thread != null) thread.interrupt();
        if (line != null) {
            try { line.stop(); } catch (Exception ignored) { }
            try { line.close(); } catch (Exception ignored) { }
        }
        publishCapture(0.0D);
    }

    @Override
    public void close() {
        running = false;
        deviceChanges.shutdownNow();
        synchronized (captureLock) {
            closeCaptureLine();
        }
        Thread thread = playbackThread;
        playbackThread = null;
        if (thread != null) thread.interrupt();
        Thread tone = testToneThread;
        testToneThread = null;
        if (tone != null) tone.interrupt();
        SourceDataLine line = playbackLine;
        playbackLine = null;
        if (line != null) {
            try { line.stop(); } catch (Exception ignored) { }
            try { line.close(); } catch (Exception ignored) { }
        }
        captureFrames.clear();
        playbackFrames.clear();
        publishOutput(0.0D);
    }
}
