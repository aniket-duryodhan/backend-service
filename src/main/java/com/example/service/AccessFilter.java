package com.example.service;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Turns an API key into a tenant and role, and writes one access log line per request. The tenant comes
 * only from the key, so a caller cannot ask for someone else's. With no keys configured, /v1 is closed.
 */
@Component
public class AccessFilter extends OncePerRequestFilter {

    static final String TENANT = "tenant";
    static final String ROLE = "role";
    private static final String ADMIN = "admin";
    private static final Logger log = LoggerFactory.getLogger(AccessFilter.class);

    private record Caller(String tenant, String role) {}

    /** Keyed by SHA-256, so the lookup time says nothing about how much of a key was right. */
    private final Map<String, Caller> callers = new HashMap<>();

    public AccessFilter(@Value("${app.tenant}") String tenant, @Value("${app.api-key}") String key,
            @Value("${app.api-keys}") String keys, @Value("${app.reader-keys}") String readers,
            @Value("${app.demo-key}") String demoKey, @Value("${app.vendor-keys}") String vendors) {
        if (!key.isBlank()) callers.put(IngestService.sha256(key.trim()), new Caller(tenant, ADMIN));
        if (!demoKey.isBlank()) callers.put(IngestService.sha256(demoKey.trim()), new Caller("demo", ADMIN));
        add(keys, ADMIN);
        add(readers, "reader");
        add(vendors, "vendor");
        if (callers.isEmpty()) log.warn("no_api_keys_configured");
    }

    private void add(String entries, String role) {
        for (String e : entries.split(",")) {
            int i = e.indexOf(':');
            if (i > 0 && i < e.trim().length() - 1) {
                callers.put(IngestService.sha256(e.substring(i + 1).trim()), new Caller(e.substring(0, i).trim(), role));
            }
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        long t0 = System.nanoTime();
        String given = req.getHeader("X-Request-Id");
        String requestId = given != null && given.matches("[A-Za-z0-9-]{8,64}") ? given : UUID.randomUUID().toString();
        MDC.put("request_id", requestId);
        res.setHeader("X-Request-Id", requestId);
        res.setHeader("Cache-Control", "no-store");
        res.setHeader("X-Content-Type-Options", "nosniff");
        String path = req.getServletPath() + (req.getPathInfo() == null ? "" : req.getPathInfo());
        try {
            if (path.startsWith("/v1/")) {
                Caller caller = caller(req);
                if (caller == null) { deny(res, 401, "API_KEY_REQUIRED"); return; }
                MDC.put("tenant", caller.tenant());
                if (!may(caller.role(), req.getMethod(), path)) { deny(res, 403, "ADMIN_KEY_REQUIRED"); return; }
                req.setAttribute(TENANT, caller.tenant());
                req.setAttribute(ROLE, caller.role());
            }
            chain.doFilter(req, res);
        } finally {
            if (!path.startsWith("/actuator")) {
                Object route = req.getAttribute("org.springframework.web.servlet.HandlerMapping.bestMatchingPattern");
                // The route pattern, not the raw URL, so nothing a caller typed reaches the log.
                log.atInfo().addKeyValue("method", req.getMethod()).addKeyValue("route", route == null ? "none" : route.toString())
                        .addKeyValue("status", res.getStatus()).addKeyValue("ms", (System.nanoTime() - t0) / 1_000_000)
                        .log("request");
            }
            MDC.clear();
        }
    }

    private Caller caller(HttpServletRequest req) {
        String key = req.getHeader("X-Api-Key");
        String auth = req.getHeader("Authorization");
        if (key == null && auth != null && auth.startsWith("Bearer ")) key = auth.substring(7);
        return key == null ? null : callers.get(IngestService.sha256(key.trim()));
    }

    private static boolean may(String role, String method, String path) {
        return switch (role) {
            case ADMIN -> true;
            case "reader" -> readerMay(path);
            case "vendor" -> method.equals("POST") && path.equals("/v1/exports/sms");
            default -> false;
        };
    }

    private static boolean readerMay(String path) {
        return path.equals("/v1/members/lookup") || path.equals("/v1/members/search") || path.equals("/v1/worklist")
                || path.equals("/v1/panel-summary") || path.equals("/v1/outcomes");
    }

    private static void deny(HttpServletResponse res, int status, String code) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"" + code + "\"}");
    }
}
