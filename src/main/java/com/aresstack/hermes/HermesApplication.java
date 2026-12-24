package com.aresstack.hermes;

import com.aresstack.hermes.desktop.Desktop;
import com.aresstack.hermes.speech.Downloads;
import com.aresstack.hermes.speech.Ear;
import com.aresstack.hermes.speech.GpuWhisper;
import com.aresstack.hermes.speech.NeuralVoice;
import com.aresstack.hermes.speech.PiperProgram;
import com.aresstack.hermes.speech.Pronunciation;
import com.aresstack.hermes.speech.Voice;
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
        Voice voice = new Voice(config.home().resolve("voices"), config.voice(), downloads, neural,
                new Pronunciation(config.home().resolve("aussprache.txt")), piper, lifelike);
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
        // Everything is fetched once, in the background; the tools say how far it is until then.
        voice.install();
        ear.install();
        if (gpu != null) gpu.install();

        RunningServer running = serve(config, new HermesTools(new Desktop(), voice, ear, downloads).specifications());
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("hermes-shutdown").unstarted(() -> {
            running.close();
            voice.close();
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
        server.start();
        return new RunningServer(server, mcp, ((ServerConnector) server.getConnectors()[0]).getLocalPort());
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
