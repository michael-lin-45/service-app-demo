package com.bankdemo.jiuwen.workflow;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;
import org.springframework.web.util.WebUtils;

/** Captures the real admitted HTTP body only while the private drain profile is enabled. */
@Component
final class WorkflowDrainInputFilter extends OncePerRequestFilter {
    private static final int MAX_BYTES = 64 * 1024;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !WorkflowBankDrain.enabled()
                || !"POST".equals(request.getMethod())
                || !"/api/jiuwen/workflow-bank/chat".equals(request.getServletPath());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        chain.doFilter(new CapturedInput(request), response);
    }

    static byte[] capturedBody(HttpServletRequest request) {
        CapturedInput input = WebUtils.getNativeRequest(request, CapturedInput.class);
        return input == null || input.overflow ? null : input.getContentAsByteArray();
    }

    private static final class CapturedInput extends ContentCachingRequestWrapper {
        private boolean overflow;

        private CapturedInput(HttpServletRequest request) {
            super(request, MAX_BYTES);
        }

        @Override
        protected void handleContentOverflow(int limit) {
            overflow = true;
        }
    }
}
