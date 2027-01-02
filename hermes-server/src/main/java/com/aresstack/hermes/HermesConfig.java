package com.aresstack.hermes;

import com.aresstack.hermes.speech.Speech;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

/**
 * Everything Hermes reads from its environment. The server settings carry the same names as in Argos and Pyloros, so
 * the AresStack webserver configures all three services alike.
 *
 * @param home         models, voices and nothing else; default {@code ~/.hermes}
 * @param voice        Piper voice id, e.g. {@code de_DE-thorsten-high}; speaks when the lifelike voice cannot
 * @param voiceEngine  {@code piper}: answers at once, for a live conversation; {@code chatterbox}:
 *                     experimental, lifelike, but it starts speaking seconds later
 * @param voiceReference a recording whose voice the lifelike voice takes over, or null for its own voice
 * @param whisperEngine {@code gpu}: whisper.cpp on the NVIDIA graphics card; {@code java}: on the processor only
 * @param whisperModel Whisper model id for that engine, e.g. {@code large-v3}
 * @param language     language Whisper is told to expect, e.g. {@code de}
 * @param microphone   part of the name of the microphone to use; null for the Windows default
 * @param ollamaUrl    the Ollama server on this computer that runs Orpheus
 * @param orpheusModel Orpheus' name in Ollama; a model on Hugging Face is named {@code hf.co/<owner>/<name>}
 * @param qwenModel    the Qwen3-TTS CustomVoice model on Hugging Face, 1.7B or the smaller 0.6B
 */
public record HermesConfig(String host, int port, String publicOrigin, String centralOauthIssuer, String securityMode,
                           String requiredScope, Path home, String voice, String voiceEngine,
                           Path voiceReference,
                           String whisperEngine, String whisperModel,
                           String language,
                           String microphone,
                           String ollamaUrl, String orpheusModel, String qwenModel) {

    /** What of this the speech library needs: everything but the server settings. */
    public Speech.Settings speech() {
        return new Speech.Settings(home, voice, voiceEngine, voiceReference, whisperEngine, whisperModel, language,
                microphone, ollamaUrl, orpheusModel, qwenModel);
    }

    public static HermesConfig fromEnvironment() {
        return from(System.getenv(), Path.of(System.getProperty("user.home")));
    }

    static HermesConfig from(Map<String, String> environment, Path userHome) {
        String portText = setting(environment, "SERVER_PORT", null);
        if (portText == null) {
            throw new IllegalArgumentException(
                    "SERVER_PORT is required (set it in the AresStack service Environment tab).");
        }
        int port;
        try {
            port = Integer.parseInt(portText);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("SERVER_PORT must be an integer: " + portText, invalid);
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("SERVER_PORT must be between 1 and 65535: " + port);
        }
        String host = setting(environment, "SERVER_HOST", "127.0.0.1");
        if (!"127.0.0.1".equals(host) && !"::1".equals(host)) {
            // Hermes shows the screen and opens the microphone: it is never reachable without the webserver in front.
            throw new IllegalArgumentException("SERVER_HOST must be a loopback address (127.0.0.1 or ::1).");
        }
        String publicOrigin = origin(setting(environment, "PUBLIC_ORIGIN", null));
        String issuer = origin(setting(environment, "CENTRAL_OAUTH_ISSUER", null));
        String securityMode = setting(environment, "SECURITY_MODE", "central-oauth").toLowerCase(Locale.ROOT);
        String scope = setting(environment, "REQUIRED_SCOPE", "hermes");
        if (scope.matches(".*\\s+.*")) {
            throw new IllegalArgumentException("REQUIRED_SCOPE must be a single OAuth scope.");
        }
        if (!"none".equals(securityMode) && !"central-oauth".equals(securityMode)) {
            throw new IllegalArgumentException("SECURITY_MODE must be 'central-oauth' or 'none'.");
        }
        if ("central-oauth".equals(securityMode)) {
            requireHttps("PUBLIC_ORIGIN", publicOrigin);
            requireHttps("CENTRAL_OAUTH_ISSUER", issuer);
        }
        String engine = setting(environment, "WHISPER_ENGINE", Speech.Settings.WHISPER_ENGINE).toLowerCase(Locale.ROOT);
        if (!"gpu".equals(engine) && !"java".equals(engine)) {
            throw new IllegalArgumentException("WHISPER_ENGINE must be 'gpu' or 'java'.");
        }
        String home = setting(environment, "HERMES_HOME", null);
        String reference = setting(environment, "VOICE_REFERENCE", null);
        String voiceEngine = setting(environment, "VOICE_ENGINE", Speech.Settings.VOICE_ENGINE).toLowerCase(Locale.ROOT);
        if (!"piper".equals(voiceEngine) && !"chatterbox".equals(voiceEngine)) {
            throw new IllegalArgumentException("VOICE_ENGINE must be 'piper' or 'chatterbox'.");
        }
        return new HermesConfig(host, port, publicOrigin, issuer, securityMode, scope,
                home == null ? userHome.resolve(".hermes") : Path.of(home),
                setting(environment, "VOICE", Speech.Settings.VOICE),
                voiceEngine,
                reference == null ? null : Path.of(reference),
                engine,
                // The largest model where the graphics card computes (about a second per answer on a current
                // card); small on the processor, where a three-second sentence took about 5 s with small and about
                // 40 s with large-v3-turbo (Ryzen 9 3900X, 24.12.2026).
                setting(environment, "WHISPER_MODEL", "gpu".equals(engine) ? Speech.Settings.GPU_MODEL
                        : Speech.Settings.PROCESSOR_MODEL),
                setting(environment, "LANGUAGE", Speech.Settings.LANGUAGE),
                setting(environment, "MICROPHONE", null),
                ollama(setting(environment, "OLLAMA_URL", Speech.Settings.OLLAMA_URL)),
                setting(environment, "ORPHEUS_MODEL", Speech.Settings.ORPHEUS_MODEL),
                setting(environment, "QWEN_MODEL", Speech.Settings.QWEN_MODEL));
    }

    private static String setting(Map<String, String> environment, String name, String fallback) {
        String value = environment.get(name);
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    /** Sentences to be spoken go there, so only a server on this computer. */
    private static String ollama(String value) {
        String origin = origin(value);
        if (!origin.matches("http://(127\\.0\\.0\\.1|localhost|\\[::1])(:\\d{1,5})?")) {
            throw new IllegalArgumentException("OLLAMA_URL must be a server on this computer, e.g. "
                    + "http://127.0.0.1:11434: " + value);
        }
        return origin;
    }

    private static String origin(String value) {
        if (value == null) return null;
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private static void requireHttps(String name, String value) {
        if (value == null || !value.startsWith("https://")) {
            throw new IllegalArgumentException(name + " must be an https origin with SECURITY_MODE=central-oauth.");
        }
    }
}
