package com.example.endpointadmin.security;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** BE-014 — the request-end step of the revoked-identity audit, at the servlet filter level. */
class RevokedAgentAccessAuditFilterTest {

    private final RevokedAgentAccessAuditor auditor = mock(RevokedAgentAccessAuditor.class);
    private final RevokedAgentAccessAuditFilter filter = new RevokedAgentAccessAuditFilter(auditor);

    @Test
    void theRejectionIsWrittenAndFlushedBeforeTheAuditStep() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/agent/heartbeat");
        MockHttpServletResponse response = spy(new MockHttpServletResponse());
        when(auditor.hasPending(request)).thenReturn(true);
        MockFilterChain chain = new MockFilterChain(new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse res) throws java.io.IOException {
                res.setStatus(401);
                res.getWriter().write("{\"error\":\"DEVICE_DECOMMISSIONED\"}");
            }
        });

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("DEVICE_DECOMMISSIONED");
        InOrder order = inOrder(response, auditor);
        order.verify(response).flushBuffer();
        order.verify(auditor).writePending(request);
    }

    @Test
    void anExceptionFromTheRequestStillRunsTheAuditStep_andIsRethrown() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/endpoint-agent/commands/next");
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(auditor.hasPending(request)).thenReturn(true);
        MockFilterChain chain = new MockFilterChain(new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse res) throws ServletException {
                throw new ServletException("boom");
            }
        });

        assertThatThrownBy(() -> filter.doFilter(request, response, chain)).isInstanceOf(ServletException.class);
        verify(auditor).writePending(request);
    }

    @Test
    void aMarkedRequestThatThrows_isNotCommitted_soTheErrorHandlingStillSetsTheStatus() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/agent/heartbeat");
        MockHttpServletResponse response = spy(new MockHttpServletResponse());
        when(auditor.hasPending(request)).thenReturn(true);
        MockFilterChain chain = new MockFilterChain(new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse res) {
                throw new IllegalStateException("boom");
            }
        });

        assertThatThrownBy(() -> filter.doFilter(request, response, chain)).isInstanceOf(IllegalStateException.class);
        assertThat(response.isCommitted()).as("no 200 is committed for a failed request").isFalse();
        verify(auditor).writePending(request);
        verify(response, never()).flushBuffer();
    }

    @Test
    void anUnmarkedRequestThatThrows_isNotCommitted_andNothingIsWritten() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/agent/heartbeat");
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(auditor.hasPending(request)).thenReturn(false);
        MockFilterChain chain = new MockFilterChain(new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse res) {
                throw new IllegalStateException("boom");
            }
        });

        assertThatThrownBy(() -> filter.doFilter(request, response, chain)).isInstanceOf(IllegalStateException.class);
        assertThat(response.isCommitted()).isFalse();
        verify(auditor, never()).writePending(request);
    }

    @Test
    void aFailingAuditWrite_leavesTheRejectionAsItIs() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/agent/heartbeat");
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(auditor.hasPending(request)).thenReturn(true);
        doThrow(new IllegalStateException("audit store down")).when(auditor).writePending(request);
        MockFilterChain chain = new MockFilterChain(new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse res) throws java.io.IOException {
                res.setStatus(409);
                res.getWriter().write("{\"error\":\"DEVICE_DECOMMISSIONED\"}");
            }
        });

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(response.getContentAsString()).contains("DEVICE_DECOMMISSIONED");
    }

    @Test
    void aFailingAuditWrite_doesNotHideTheRequestsOwnException() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/agent/heartbeat");
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(auditor.hasPending(request)).thenReturn(true);
        doThrow(new IllegalStateException("audit store down")).when(auditor).writePending(request);
        MockFilterChain chain = new MockFilterChain(new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse res) throws ServletException {
                throw new ServletException("request failed");
            }
        });

        assertThatThrownBy(() -> filter.doFilter(request, response, chain))
                .isInstanceOf(ServletException.class).hasMessage("request failed");
        assertThat(response.isCommitted()).isFalse();
    }

    @Test
    void nothingMarked_nothingWritten() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/agent/heartbeat");
        when(auditor.hasPending(request)).thenReturn(false);
        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
        verify(auditor, never()).writePending(request);
    }
}
