package com.aresstack.hermes.speech;

import org.junit.jupiter.api.Test;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoudspeakerTest {
    @Test
    void theCueIsAValidShortWav() throws Exception {
        byte[] wav = Loudspeaker.tone(880, 140);

        try (AudioInputStream audio = AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav))) {
            AudioFormat format = audio.getFormat();
            assertEquals(22050f, format.getSampleRate());
            assertEquals(1, format.getChannels());
            assertEquals(16, format.getSampleSizeInBits());
            assertEquals(22050 * 140 / 1000, audio.getFrameLength());
        }
    }

    private static byte[] wavOf(short... samples) {
        byte[] wav = new byte[44 + samples.length * 2];
        for (int i = 0; i < samples.length; i++) {
            wav[44 + 2 * i] = (byte) samples[i];
            wav[45 + 2 * i] = (byte) (samples[i] >> 8);
        }
        return wav;
    }

    private static short sample(byte[] wav, int index) {
        return (short) ((wav[44 + 2 * index] & 0xff) | (wav[45 + 2 * index] << 8));
    }

    @Test
    void raisesAQuietVoiceToNineTenthsOfFullScale() {
        byte[] loud = Loudspeaker.loud(wavOf((short) 0, (short) 5000, (short) -10000, (short) 2500));

        assertEquals(0, sample(loud, 0));
        assertEquals(-29490, sample(loud, 2), 2);
        assertEquals(14745, sample(loud, 1), 2);
        assertEquals(7373, sample(loud, 3), 2);
    }

    @Test
    void leavesAVoiceThatIsLoudEnoughUntouched() {
        byte[] wav = wavOf((short) 100, (short) 30000, (short) -200);

        assertSame(wav, Loudspeaker.loud(wav));
    }

    @Test
    void doesNotTurnNearSilenceIntoNoise() {
        byte[] loud = Loudspeaker.loud(wavOf((short) 20, (short) -30));

        assertEquals(200, sample(loud, 0));
        assertEquals(-300, sample(loud, 1));
    }

    @Test
    void theCueStartsAndEndsSilentlySoItDoesNotClick() {
        byte[] wav = Loudspeaker.tone(880, 140);

        assertEquals(0, wav[44]);
        assertEquals(0, wav[45]);
        int last = (short) ((wav[wav.length - 2] & 0xff) | (wav[wav.length - 1] << 8));
        assertTrue(Math.abs(last) < 900, "last sample " + last);
    }
}
