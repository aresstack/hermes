package com.aresstack.hermes;

import com.aresstack.hermes.desktop.Desktop;
import com.aresstack.hermes.speech.Downloads;
import com.aresstack.hermes.speech.Ear;
import com.aresstack.hermes.speech.GpuWhisper;
import com.aresstack.hermes.speech.NeuralVoice;
import com.aresstack.hermes.speech.OrpheusVoice;
import com.aresstack.hermes.speech.QwenVoice;
import com.aresstack.hermes.speech.PiperProgram;
import com.aresstack.hermes.speech.Pronunciation;
import com.aresstack.hermes.speech.Voice;
import com.aresstack.hermes.speech.Voices;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.ee10.servlet.FilterHolder;
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.ee10.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Standalone managed JAR, started like Argos and Pyloros: Streamable HTTP MCP at the root of a loopback port, the
 * AresStack webserver in front of it for TLS and OAuth.
 */
public final class HermesApplication {
    private HermesApplication() {
    }

    public static void main(String[] args) throws Exception {
        HermesConfig config = HermesConfig.fromEnvironment();
        Files.createDirectories(config.home());
        Downloads downloads = new Downloads();
        boolean lifelike = "chatterbox".equals(config.voiceEngine());
        NeuralVoice neural = new NeuralVoice(config.home().resolve("tts"), config.language(),
                config.voiceReference(), downloads);
        PiperProgram piper = new PiperProgram(config.home(), config.home().resolve("voices")
                .resolve(config.voice()).resolve(config.voice() + ".onnx"), downloads);
        Pronunciation pronunciation = new Pronunciation(config.home().resolve("aussprache.txt"));
        Voice voice = new Voice(config.home().resolve("voices"), config.voice(), downloads, neural,
                pronunciation, piper, lifelike);
        // Further Piper voices a caller names for single utterances, each fetched when first asked for.
        // The generators on the graphics card: nothing of them is fetched or loaded until the user asks for it or
        // a caller names one that is on the machine.
        Voices voices = new Voices(config.home(), voice, downloads, pronunciation)
                .with(new OrpheusVoice(config.home(), config.ollamaUrl(), config.orpheusModel(), downloads))
                .with(new QwenVoice(config.home(), config.qwenModel(), config.language(), downloads));
        piper.install();
        // The lifelike voice takes four gigabytes of graphics memory; load it only where it is asked for.
        if (lifelike) neural.warmUp();
        boolean onGraphicsCard = "gpu".equals(config.whisperEngine());
        GpuWhisper gpu = onGraphicsCard
                ? new GpuWhisper(config.home(), config.whisperModel(), config.language(), downloads) : null;
        Ear ear = new Ear(config.home().resolve("models"),
                Path.of(System.getProperty("user.home"), ".space-harvester", "models"),
                onGraphicsCard ? HermesConfig.PROCESSOR_MODEL : config.whisperModel(), config.language(), downloads,
                config.microphone(), gpu);
        // The ear knows what the voices are saying, so it can listen while they speak and tell the user from them.
        ear.hears(voices.own());
        // Everything is fetched once, in the background; the tools say how far it is until then.
        voice.install();
        ear.install();
        if (gpu != null) gpu.install();

        HermesTools tools = new HermesTools(new Desktop(), voices, ear, downloads);
        // Ear and voice for programs on this computer: speak text that is still being written, and listen.
        LocalDoor.Speaker speaker = new LocalDoor.Speaker() {
            @Override
            public String speak(String name, java.io.Reader text) throws Exception {
                return voices.speak(name, text);
            }

            @Override
            public String speak(String name, java.io.Reader text, java.util.function.Consumer<String> saying)
                    throws Exception {
                return voices.speak(name, text, saying);
            }
        };
        LocalDoor.Listener listener = new LocalDoor.Listener() {
            @Override
            public LocalDoor.Heard listen(int max, int wait, int pause, boolean cue) throws Exception {
                return listen(max, wait, pause, cue, null);
            }

            @Override
            public LocalDoor.Heard listen(int max, int wait, int pause, boolean cue,
                                          java.util.function.Consumer<String> soFar) throws Exception {
                Ear.Heard heard = ear.listen(max, wait, pause, cue, soFar);
                return new LocalDoor.Heard(heard.text(), heard.note());
            }

            @Override
            public LocalDoor.Heard listenOpen(int max, int wait, int pause, java.util.function.Consumer<String> soFar,
                                              java.util.function.Consumer<String> interrupting) throws Exception {
                Ear.Heard heard = ear.listenOpen(max, wait, pause, soFar, interrupting);
                return new LocalDoor.Heard(heard.text(), heard.note());
            }
        };
        RunningServer running = serve(config, tools.specifications(),
                token -> new LocalDoor(speaker, listener, ear::stop, tools::describe,
                        new LocalDoor.Generators() {
                            @Override
                            public String list() {
                                return voices.catalogue();
                            }

                            @Override
                            public String install(String generator) {
                                return voices.install(generator);
                            }

                            @Override
                            public String cancel(String generator) {
                                return voices.cancel(generator);
                            }
                        }, token));
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("hermes-shutdown").unstarted(() -> {
            running.close();
            voices.close();
            if (gpu != null) gpu.close();
        }));
        System.out.println("Hermes ready: http://" + config.host() + ":" + running.port()
                + "/ (MCP root, health: /health, voice: " + config.voice() + ", whisper: " + config.whisperModel()
                + " on " + (onGraphicsCard ? "the graphics card" : "the processor") + ")");
        running.server().join();
    }

    /** The started HTTP endpoint. */
    public record RunningServer(Server server, McpSyncServer mcp, int port) implements AutoCloseable {
        @Override
        public void close() {
            try {
                server.stop();
            } catch (Exception error) {
                System.err.println("Failed to stop Hermes HTTP server: " + error.getMessage());
            }
            mcp.close();
        }
    }

    /** Publishes the tools over Streamable HTTP on the configured loopback port (0 picks a free one). */
    public static RunningServer serve(HermesConfig config, List<SyncToolSpecification> tools) throws Exception {
        return serve(config, tools, null);
    }

    /**
     * @param localDoor builds the door for programs on this computer from its token, or null for none; the token
     *                  and the door's address are written into Hermes's home once the port is known
     */
    public static RunningServer serve(HermesConfig config, List<SyncToolSpecification> tools,
                                      java.util.function.Function<String, LocalDoor> localDoor) throws Exception {
        HttpServletStreamableServerTransportProvider transport =
                HttpServletStreamableServerTransportProvider.builder().mcpEndpoint("/").build();
        McpSyncServer mcp = McpServer.sync(transport)
                .serverInfo("hermes", HermesTools.VERSION)
                .capabilities(ServerCapabilities.builder().tools(true).build())
                .instructions(HermesTools.INSTRUCTIONS)
                .tools(tools).build();

        Server server = new Server(new InetSocketAddress(config.host(), config.port()));
        ServletContextHandler context = new ServletContextHandler();
        context.setContextPath("/");
        ServletHolder mcpServlet = new ServletHolder(new RootMcpServlet(transport));
        mcpServlet.setAsyncSupported(true);
        context.addServlet(mcpServlet, "/");
        FilterHolder authorization = new FilterHolder(new McpAuthorizationFilter(config));
        authorization.setAsyncSupported(true);
        context.addFilter(authorization, "/", EnumSet.of(DispatcherType.REQUEST, DispatcherType.ASYNC));
        context.addServlet(new ServletHolder(new HealthServlet()), "/health");
        context.addServlet(new ServletHolder(new ProtectedResourceServlet(config)),
                "/.well-known/oauth-protected-resource");
        server.setHandler(context);
        String token = null;
        if (localDoor != null) {
            // The token exists before the server answers; its file is written with the port, right after start.
            byte[] random = new byte[32];
            new java.security.SecureRandom().nextBytes(random);
            token = java.util.HexFormat.of().formatHex(random);
            context.addServlet(new ServletHolder(localDoor.apply(token)), "/local/*");
        }
        server.start();
        int port = ((ServerConnector) server.getConnectors()[0]).getLocalPort();
        if (token != null) LocalDoor.announce(config.home(), config.host(), port, token);
        return new RunningServer(server, mcp, port);
    }

    static final class ProtectedResourceServlet extends HttpServlet {
        private final byte[] metadata;

        ProtectedResourceServlet(HermesConfig config) throws IOException {
            Map<String, Object> data = new LinkedHashMap<>();
            if (config.publicOrigin() != null) {
                data.put("resource", config.publicOrigin() + "/");
                data.put("authorization_servers", List.of(config.centralOauthIssuer() == null
                        ? config.publicOrigin() : config.centralOauthIssuer()));
                data.put("scopes_supported", List.of(config.requiredScope()));
                data.put("bearer_methods_supported", List.of("header"));
            }
            metadata = new ObjectMapper().writeValueAsBytes(data);
        }

        @Override
        protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
            response.setStatus(HttpServletResponse.SC_OK);
            response.setContentType("application/json; charset=utf-8");
            response.getOutputStream().write(metadata);
        }
    }

    static final class HealthServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
            response.setStatus(HttpServletResponse.SC_OK);
            response.setContentType("application/json; charset=utf-8");
            response.getOutputStream().write(
                    "{\"status\":\"UP\",\"service\":\"hermes\"}".getBytes(StandardCharsets.UTF_8));
        }
    }
}
