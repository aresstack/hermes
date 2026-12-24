package com.aresstack.hermes.speech;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VoiceTest {
    @Test
    void findsAVoiceInThePiperCollection() {
        List<Downloads.File> files = Voice.files(Path.of("voices"), "de_DE-thorsten-high");

        assertEquals("https://huggingface.co/rhasspy/piper-voices/resolve/main/de/de_DE/thorsten/high/"
                + "de_DE-thorsten-high.onnx", files.get(0).source().toString());
        assertEquals(Path.of("voices", "de_DE-thorsten-high", "de_DE-thorsten-high.onnx.json"),
                files.get(1).target());
    }

    @Test
    void rejectsAVoiceIdItCannotPlace() {
        assertThrows(IllegalArgumentException.class, () -> Voice.files(Path.of("voices"), "thorsten"));
    }

    @Test
    void speaksSentenceBySentence() {
        assertEquals(List.of("Der Build ist durch.", "Soll ich committen?", "Zwei Dinge:", "erstens das."),
                Voice.sentences("Der Build ist durch. Soll ich committen?\nZwei Dinge: erstens das."));
        assertTrue(Voice.sentences("  \n ").isEmpty());
    }

    @Test
    void cutsAnEndlessSentenceAtAWord() {
        List<String> pieces = Voice.sentences("wort ".repeat(200));

        assertTrue(pieces.size() > 1);
        for (String piece : pieces) {
            assertTrue(piece.length() <= 400);
            assertTrue(piece.endsWith("wort"));
        }
    }
}
