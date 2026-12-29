package com.aresstack.hermes;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HermesConfigTest {
    private static final Path HOME = Path.of("home");

    @Test
    void localRunNeedsOnlyAPort() {
        HermesConfig config = HermesConfig.from(Map.of("SERVER_PORT", "18099", "SECURITY_MODE", "none"), HOME);

        assertEquals("127.0.0.1", config.host());
        assertEquals(18099, config.port());
        assertEquals(HOME.resolve(".hermes"), config.home());
        assertEquals("de_DE-thorsten-high", config.voice());
        assertEquals("piper", config.voiceEngine());
        assertEquals("gpu", config.whisperEngine());
        assertEquals("large-v3", config.whisperModel());
        assertEquals("de", config.language());
        assertEquals("hermes", config.requiredScope());
    }

    @Test
    void protectedRunNeedsHttpsOrigins() {
        assertThrows(IllegalArgumentException.class, () -> HermesConfig.from(Map.of("SERVER_PORT", "8086"), HOME));

        HermesConfig config = HermesConfig.from(Map.of("SERVER_PORT", "8086",
                "PUBLIC_ORIGIN", "https://hermes.example.org/",
                "CENTRAL_OAUTH_ISSUER", "https://hermes.example.org"), HOME);

        assertEquals("central-oauth", config.securityMode());
        assertEquals("https://hermes.example.org", config.publicOrigin());
    }

    @Test
    void neverListensBeyondThisMachine() {
        assertThrows(IllegalArgumentException.class, () -> HermesConfig.from(
                Map.of("SERVER_PORT", "8086", "SECURITY_MODE", "none", "SERVER_HOST", "0.0.0.0"), HOME));
    }

    @Test
    void onTheProcessorTheSmallModelIsTheDefault() {
        HermesConfig config = HermesConfig.from(
                Map.of("SERVER_PORT", "18099", "SECURITY_MODE", "none", "WHISPER_ENGINE", "java"), HOME);

        assertEquals("java", config.whisperEngine());
        assertEquals("small", config.whisperModel());
        assertThrows(IllegalArgumentException.class, () -> HermesConfig.from(
                Map.of("SERVER_PORT", "18099", "SECURITY_MODE", "none", "WHISPER_ENGINE", "cloud"), HOME));
    }

    @Test
    void portIsRequired() {
        assertThrows(IllegalArgumentException.class, () -> HermesConfig.from(Map.of("SECURITY_MODE", "none"), HOME));
    }

    @Test
    void theGeneratorsHaveDefaultsAndOllamaMustBeOnThisComputer() {
        HermesConfig config = HermesConfig.from(Map.of("SERVER_PORT", "18099", "SECURITY_MODE", "none"), HOME);

        assertEquals("http://127.0.0.1:11434", config.ollamaUrl());
        assertEquals("Qwen/Qwen3-TTS-12Hz-1.7B-CustomVoice", config.qwenModel());
        assertEquals("hf.co/freddyaboulton/3b-de-ft-research_release-Q4_K_M-GGUF", config.orpheusModel());
        assertEquals("http://localhost:11500", HermesConfig.from(Map.of("SERVER_PORT", "18099",
                "SECURITY_MODE", "none", "OLLAMA_URL", "http://localhost:11500/"), HOME).ollamaUrl());
        // Sentences to be spoken go to that server.
        assertThrows(IllegalArgumentException.class, () -> HermesConfig.from(Map.of("SERVER_PORT", "18099",
                "SECURITY_MODE", "none", "OLLAMA_URL", "https://ollama.example.org"), HOME));
    }
}
