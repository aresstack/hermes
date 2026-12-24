package com.aresstack.hermes.speech;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.win32.StdCallLibrary;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Plays WAV data on the Windows default output device and returns when it has been played.
 *
 * <p>Through Windows' own {@code PlaySound}, not through Java Sound: on a Sound Blaster AE-7 switched to its
 * loudspeaker output, Java Sound's DirectSound lines either refused every format or played into nothing without an
 * error, while everything played through Windows itself was audible (measured over the card's loopback input,
 * 24.12.2026). Java Sound is only the fallback where {@code PlaySound} is not available or fails.
 */
final class Loudspeaker {
    private static final int SND_SYNC = 0x0000;
    private static final int SND_NODEFAULT = 0x0002;
    private static final int SND_MEMORY = 0x0004;

    interface WinMM extends StdCallLibrary {
        boolean PlaySoundW(byte[] sound, Pointer module, int flags);
    }

    private static final WinMM WINMM = load();

    private Loudspeaker() {
    }

    private static WinMM load() {
        try {
            return System.getProperty("os.name", "").startsWith("Windows") ? Native.load("winmm", WinMM.class) : null;
        } catch (LinkageError unavailable) {
            return null;
        }
    }

    static void play(byte[] wav) throws Exception {
        if (WINMM != null && WINMM.PlaySoundW(wav, null, SND_MEMORY | SND_SYNC | SND_NODEFAULT)) return;
        try (AudioInputStream audio = AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav))) {
            AudioFormat format = audio.getFormat();
            try (SourceDataLine line = AudioSystem.getSourceDataLine(format)) {
                line.open(format);
                line.start();
                byte[] buffer = new byte[8192];
                for (int read; (read = audio.read(buffer)) > 0; ) line.write(buffer, 0, read);
                line.drain();
            }
        }
    }

    /** A short tone that tells the user the microphone is open now. */
    static void cue() {
        try {
            play(tone(880, 140));
        } catch (Exception noLoudspeaker) {
            // Listening works without the tone.
        }
    }

    /** A sine tone as 16-bit mono WAV at 22.05 kHz, faded in and out so it does not click. */
    static byte[] tone(int hertz, int millis) {
        int rate = 22050, samples = rate * millis / 1000;
        ByteBuffer wav = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN);
        wav.put(new byte[]{'R', 'I', 'F', 'F'}).putInt(36 + samples * 2);
        wav.put(new byte[]{'W', 'A', 'V', 'E', 'f', 'm', 't', ' '}).putInt(16);
        wav.putShort((short) 1).putShort((short) 1).putInt(rate).putInt(rate * 2);
        wav.putShort((short) 2).putShort((short) 16);
        wav.put(new byte[]{'d', 'a', 't', 'a'}).putInt(samples * 2);
        for (int i = 0; i < samples; i++) {
            double fade = Math.min(1.0, Math.min(i, samples - i) / (rate * 0.01));
            wav.putShort((short) (Math.sin(2 * Math.PI * hertz * i / rate) * 6000 * fade));
        }
        return wav.array();
    }
}
