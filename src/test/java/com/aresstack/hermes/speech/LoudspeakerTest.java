package com.aresstack.hermes.speech;

import org.junit.jupiter.api.Test;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    @Test
    void theCueStartsAndEndsSilentlySoItDoesNotClick() {
        byte[] wav = Loudspeaker.tone(880, 140);

        assertEquals(0, wav[44]);
        assertEquals(0, wav[45]);
        int last = (short) ((wav[wav.length - 2] & 0xff) | (wav[wav.length - 1] << 8));
        assertTrue(Math.abs(last) < 400, "last sample " + last);
    }
}
