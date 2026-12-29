package com.aresstack.hermes.speech;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class VoicesTest {
    @TempDir Path root;

    private Voice voice(String id) {
        return new Voice(root, id, new Downloads());
    }

    private void onTheMachine(String id) throws Exception {
        Files.createDirectories(root.resolve(id));
        Files.writeString(root.resolve(id).resolve(id + ".onnx"), "voice");
        Files.writeString(root.resolve(id).resolve(id + ".onnx.json"), "{}");
    }

    @Test
    void withoutANameTheUsualVoiceSpeaks() {
        Voice usual = voice("de_DE-thorsten-high");
        try (Voices voices = new Voices(usual, this::voice)) {
            assertSame(usual, voices.speaker(null));
            assertSame(usual, voices.speaker("  "));
            assertSame(usual, voices.speaker("de_DE-thorsten-high"));
        }
    }

    @Test
    void aNamedVoiceOnTheMachineSpeaksItselfAndIsMadeOnlyOnce() throws Exception {
        onTheMachine("de_DE-eva_k-x_low");
        int[] made = {0};
        try (Voices voices = new Voices(voice("de_DE-thorsten-high"), id -> {
            made[0]++;
            return voice(id);
        })) {
            Voice eva = voices.speaker("de_DE-eva_k-x_low");

            assertEquals("de_DE-eva_k-x_low", eva.id());
            assertSame(eva, voices.speaker(" de_DE-eva_k-x_low "));
            assertEquals(1, made[0]);
        }
    }

    @Test
    void whatIsNoPiperVoiceIdIsRefusedBeforeAnyFolderIsTouched() {
        try (Voices voices = new Voices(voice("de_DE-thorsten-high"), this::voice)) {
            assertThrows(IllegalArgumentException.class, () -> voices.speaker("../../geheim"));
            assertThrows(IllegalArgumentException.class, () -> voices.speaker("ramona"));
        }
    }
}
