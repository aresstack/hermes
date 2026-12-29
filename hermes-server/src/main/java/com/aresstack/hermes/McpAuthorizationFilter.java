package com.aresstack.hermes;

import com.aresstack.anauthentia.jwt.JwtAccessTokenValidator;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.function.Predicate;

/**
 * Central JWT authorization, the same check as in Argos and Pyloros. Only the MCP endpoint is protected; health and
 * the RFC 9728 metadata are public. A request without a valid token for the required scope gets 401 and nothing else.
 */
final class McpAuthorizationFilter implements Filter {
    private static final String BEARER_PREFIX = "Bearer ";
    private final Predicate<String> authorized;
    private final String resourceMetadata;
    private final boolean authenticationDisabled;

    McpAuthorizationFilter(HermesConfig config) {
        this(config, verifier(config));
    }

    // Test seam.
    McpAuthorizationFilter(HermesConfig config, Predicate<String> authorized) {
        this.authorized = authorized;
        this.authenticationDisabled = "none".equals(config.securityMode());
        this.resourceMetadata = config.publicOrigin() == null
                ? null : config.publicOrigin() + "/.well-known/oauth-protected-resource";
    }

    private static Predicate<String> verifier(HermesConfig config) {
        if ("none".equals(config.securityMode())) return token -> true;
        String issuer = config.centralOauthIssuer();
        String scope = config.requiredScope();
        try {
            JwtAccessTokenValidator validator = JwtAccessTokenValidator.forRemoteJwks(
                    issuer, issuer + "/", URI.create(issuer + "/.well-known/jwks.json").toURL());
            return token -> validator.validate(token).filter(access -> access.hasScope(scope)).isPresent();
        } catch (IOException invalidJwksUrl) {
            throw new IllegalArgumentException("Invalid CENTRAL_OAUTH_ISSUER: " + issuer, invalidJwksUrl);
        }
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (authenticationDisabled) {
            chain.doFilter(request, response);
            return;
        }
        HttpServletRequest http = (HttpServletRequest) request;
        HttpServletResponse result = (HttpServletResponse) response;
        String authorization = http.getHeader("Authorization");
        boolean allowed = false;
        if (authorization != null && authorization.startsWith(BEARER_PREFIX)
                && !authorization.substring(BEARER_PREFIX.length()).isBlank()) {
            try {
                allowed = authorized.test(authorization.substring(BEARER_PREFIX.length()).trim());
            } catch (Exception validationFailure) {
                allowed = false; // No fallback to unauthenticated access.
            }
        }
        if (!allowed) {
            result.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            result.setContentType("application/json; charset=utf-8");
            String challenge = "Bearer error=\"invalid_token\"";
            if (resourceMetadata != null) {
                challenge += ", resource_metadata=\"" + resourceMetadata + "\"";
            }
            result.setHeader("WWW-Authenticate", challenge);
            result.getOutputStream().write("{\"error\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        chain.doFilter(request, response);
    }
}
