package com.aresstack.hermes;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

/**
 * Everything Hermes reads from its environment. The server settings carry the same names as in Argos and Pyloros, so
 * the AresStack webserver configures all three services alike.
 *
 * @param home         models, voices and nothing else; default {@code ~/.hermes}
 * @param voice        Piper voice id, e.g. {@code de_DE-thorsten-high}
 * @param whisperModel Whisper model id, e.g. {@code small} or {@code large-v3-turbo}
 * @param language     language Whisper is told to expect, e.g. {@code de}
 * @param microphone   part of the name of the microphone to use; null for the Windows default
 */
public record HermesConfig(String host, int port, String publicOrigin, String centralOauthIssuer, String securityMode,
                           String requiredScope, Path home, String voice, String whisperModel, String language,
                           String microphone) {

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
        String home = setting(environment, "HERMES_HOME", null);
        return new HermesConfig(host, port, publicOrigin, issuer, securityMode, scope,
                home == null ? userHome.resolve(".hermes") : Path.of(home),
                setting(environment, "VOICE", "de_DE-thorsten-high"),
                // small, not the largest: measured on the development machine (24.12.2026), a three-second sentence
                // took about 5 s with small and about 40 s with large-v3-turbo. A conversation needs the former.
                setting(environment, "WHISPER_MODEL", "small"),
                setting(environment, "LANGUAGE", "de"),
                setting(environment, "MICROPHONE", null));
    }

    private static String setting(Map<String, String> environment, String name, String fallback) {
        String value = environment.get(name);
        return value == null || value.isBlank() ? fallback : value.strip();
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
