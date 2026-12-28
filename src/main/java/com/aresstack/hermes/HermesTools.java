package com.aresstack.hermes;

import com.aresstack.hermes.desktop.Desktop;
import com.aresstack.hermes.speech.Downloads;
import com.aresstack.hermes.speech.Ear;
import com.aresstack.hermes.speech.Voices;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ImageContent;
import io.modelcontextprotocol.spec.McpSchema.JsonSchema;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;

import java.util.Base64;
import java.util.List;
import java.util.Map;

/** The tools Hermes publishes: see the user's programs, speak to the user, hear the user. */
final class HermesTools {
    static final String VERSION = "0.1.0";
    static final String INSTRUCTIONS = "Hermes runs on the user's own Windows computer. With it you can look at "
            + "any program window (windows, screenshot) and talk with the user by voice (speak, listen, ask). "
            + "speak and ask play sound on the user's loudspeakers, listen and ask open their microphone until "
            + "they stop talking: use them when the user is in a spoken conversation with you or asked for it, "
            + "and keep what you say short, as in a conversation. The user speaks German unless they say otherwise.";

    private final Desktop desktop;
    private final Voices voices;
    private final Ear ear;
    private final Downloads downloads;

    HermesTools(Desktop desktop, Voices voices, Ear ear, Downloads downloads) {
        this.desktop = desktop;
        this.voices = voices;
        this.ear = ear;
        this.downloads = downloads;
    }

    List<SyncToolSpecification> specifications() {
        Map<String, Object> listening = Map.of(
                "max_seconds", field("integer", "Longest recording in seconds (5-80, default 40)"),
                "wait_seconds", field("integer", "How long to wait for the first word (2-60, default 12)"),
                "pause_ms", field("integer", "Silence that ends the answer, in milliseconds (600-5000, "
                        + "default 1500)"));
        return List.of(
                text("windows", "List the program windows open on the user's desktop, topmost first: id, title, "
                                + "program and size. Use an id or part of a title with screenshot.",
                        Map.of(), List.of(), args -> windows()),
                picture("screenshot", "Take a picture of one program window as it looks right now, also when "
                                + "other windows cover it, or of the whole desktop when no window is named. "
                                + "Example: {\"window\":\"AiTrader\"}",
                        Map.of("window", field("string", "Window id from windows, or part of its title or "
                                        + "program name. Omit for the whole desktop."),
                                "max_width", field("integer", "Scale wider pictures down to this width in "
                                        + "pixels (default 1600)")),
                        List.of(), args -> desktop.capture(optionalString(args, "window"),
                                number(args, "max_width", 1600, 200, 4000))),
                text("speak", "Say something to the user through their loudspeakers with a local voice. Returns "
                                + "when the last word has been spoken. Example: {\"text\":\"Der Build ist durch.\"}",
                        Map.of("text", field("string", "What to say, in the user's language, in plain sentences "
                                        + "without markup"),
                                "voice", field("string", "Optional: another voice for this text: a Piper voice "
                                        + "such as de_DE-ramona-low (fetched on first use; until then the usual "
                                        + "voice speaks), or a speaker of a generator the user has added, such "
                                        + "as orpheus:Thomas or qwen:Serena (status lists them). Several "
                                        + "separated by commas: the first that can speak does. Omit for the "
                                        + "usual voice.")),
                        List.of("text"), args -> voices.speak(optionalString(args, "voice"), string(args, "text"))),
                text("listen", "Open the user's microphone, wait until they have spoken and paused, and return "
                                + "what they said as text (recognised locally). A short tone tells them when to "
                                + "speak.", listening, List.of(), args -> heard(listen(args))),
                text("ask", "Say something to the user and return their spoken answer as text: speak followed by "
                                + "listen in one call. Example: {\"text\":\"Soll ich das so committen?\"}",
                        merged(Map.of("text", field("string", "What to say before listening")), listening),
                        List.of("text"), args -> {
                            voices.speak(null, string(args, "text"));
                            return heard(listen(args));
                        }),
                text("status", "Report whether voice and speech recognition are ready on the user's computer, "
                                + "which models they use and how far pending model downloads are.",
                        Map.of(), List.of(), args -> status()));
    }

    private String windows() {
        StringBuilder text = new StringBuilder();
        for (Desktop.Window window : desktop.windows()) {
            text.append(window.id()).append("  ").append(window.title()).append("  [").append(window.program())
                    .append(window.minimized() ? ", minimiert" : ", " + window.width() + "×" + window.height())
                    .append("]\n");
        }
        return text.length() == 0 ? "Keine Fenster offen." : text.toString().stripTrailing();
    }

    private Ear.Heard listen(Map<String, Object> args) throws Exception {
        return ear.listen(number(args, "max_seconds", 40, 5, 80), number(args, "wait_seconds", 12, 2, 60),
                number(args, "pause_ms", 1500, 600, 5000), true);
    }

    private static String heard(Ear.Heard heard) {
        String text = heard.text().isEmpty() ? "(nichts verstanden)" : heard.text();
        return heard.note().isEmpty() ? text : text + "\n[" + heard.note() + "]";
    }

    /** Voice, recognition, microphone and pending downloads, as the status tool reports them. */
    String describe() {
        return status();
    }

    private String status() {
        String pending = downloads.describe();
        return "Stimme: " + voices.describe()
                + "\nSpracherkennung: " + ear.describe()
                + "\nMikrofon: " + ear.microphone() + " (vorhanden: " + String.join("; ", Ear.microphones()) + ")"
                + (pending.isEmpty() ? "" : "\nDownloads:\n" + pending);
    }

    // --- tool plumbing, as in Argos ---

    interface Handler<T> {
        T apply(Map<String, Object> arguments) throws Exception;
    }

    static SyncToolSpecification text(String name, String description, Map<String, Object> properties,
                                      List<String> required, Handler<String> handler) {
        return SyncToolSpecification.builder()
                .tool(Tool.builder().name(name).description(description)
                        .inputSchema(new JsonSchema("object", properties, required, false, Map.of(), Map.of()))
                        .build())
                .callHandler((exchange, request) -> {
                    try {
                        return CallToolResult.builder().addTextContent(
                                handler.apply(request.arguments() == null ? Map.of() : request.arguments())).build();
                    } catch (Exception error) {
                        return failure(error);
                    }
                }).build();
    }

    static SyncToolSpecification picture(String name, String description, Map<String, Object> properties,
                                         List<String> required, Handler<Desktop.Picture> handler) {
        return SyncToolSpecification.builder()
                .tool(Tool.builder().name(name).description(description)
                        .inputSchema(new JsonSchema("object", properties, required, false, Map.of(), Map.of()))
                        .build())
                .callHandler((exchange, request) -> {
                    try {
                        Desktop.Picture picture = handler.apply(
                                request.arguments() == null ? Map.of() : request.arguments());
                        return CallToolResult.builder().content(List.of(
                                new ImageContent(null, Base64.getEncoder().encodeToString(picture.png()),
                                        "image/png"),
                                new TextContent(picture.note()))).build();
                    } catch (Exception error) {
                        return failure(error);
                    }
                }).build();
    }

    static CallToolResult failure(Exception error) {
        String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        return CallToolResult.builder().isError(true).addTextContent(message).build();
    }

    static Map<String, Object> field(String type, String description) {
        return Map.of("type", type, "description", description);
    }

    static Map<String, Object> merged(Map<String, Object> first, Map<String, Object> second) {
        Map<String, Object> all = new java.util.LinkedHashMap<>(first);
        all.putAll(second);
        return all;
    }

    static String string(Map<String, Object> arguments, String name) {
        String value = optionalString(arguments, name);
        if (value == null) throw new IllegalArgumentException("Missing argument: " + name);
        return value;
    }

    static String optionalString(Map<String, Object> arguments, String name) {
        Object value = arguments.get(name);
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    static int number(Map<String, Object> arguments, String name, int fallback, int min, int max) {
        Object value = arguments.get(name);
        int number = fallback;
        if (value instanceof Number given) number = given.intValue();
        else if (value instanceof String text && !text.isBlank()) number = Integer.parseInt(text.strip());
        return Math.max(min, Math.min(max, number));
    }
}
