package com.aresstack.hermes;

import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Root endpoint as in Argos: POST serves Streamable HTTP JSON-RPC, GET answers 405 instead of a pretend SSE stream. */
final class RootMcpServlet extends HttpServlet {
    private final HttpServletStreamableServerTransportProvider transport;

    RootMcpServlet(HttpServletStreamableServerTransportProvider transport) {
        this.transport = Objects.requireNonNull(transport, "transport");
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
        response.setHeader("Allow", "POST");
        response.setContentType("application/json; charset=utf-8");
        response.getOutputStream().write(
                "{\"error\":\"GET is not supported on the MCP endpoint\"}".getBytes(StandardCharsets.UTF_8));
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        transport.service(request, response);
    }

    @Override
    protected void doDelete(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        transport.service(request, response);
    }
}
