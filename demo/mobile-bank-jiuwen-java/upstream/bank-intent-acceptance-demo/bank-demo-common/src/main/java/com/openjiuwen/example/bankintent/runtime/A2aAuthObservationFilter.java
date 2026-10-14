/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.runtime;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;

import java.io.IOException;

/**
 * Observes the inbound {@code Authorization} header on the downstream A2A {@code /a2a} endpoint.
 *
 * <p>FEAT-043 acceptance relies on this to prove that outbound authentication material injected by
 * the intent router actually reaches the target agent on the HTTP header layer, and only there
 * (never in the A2A message/task body). The header value is logged under a stable marker so
 * {@code LogTailProbe} can assert on it.
 *
 * @since 0.1.2
 */
public class A2aAuthObservationFilter extends OncePerRequestFilter {
    /** Stable log marker consumed by FEAT-043 acceptance assertions. */
    public static final String LOG_MARKER = "BANK_DEMO_A2A_AUTH";

    private static final Logger LOG = LoggerFactory.getLogger(A2aAuthObservationFilter.class);

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String authorization = request.getHeader("Authorization");
        String observed = authorization == null || authorization.isBlank() ? "<none>" : authorization;
        ContentCachingRequestWrapper wrapped = new ContentCachingRequestWrapper(request, 1024 * 1024);
        filterChain.doFilter(wrapped, response);
        String body = new String(wrapped.getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        LOG.info("{} path={} authorization={} body={}", LOG_MARKER, request.getRequestURI(), observed, body);
    }
}