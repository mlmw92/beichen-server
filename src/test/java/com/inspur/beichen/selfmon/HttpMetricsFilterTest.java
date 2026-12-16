package com.inspur.beichen.selfmon;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** HTTP 指标过滤器：统计全部请求，4xx/5xx 计入错误数。 */
class HttpMetricsFilterTest {

    @Test
    void countsRequestsAndErrorStatuses() throws Exception {
        SelfMonitor monitor = new SelfMonitor("v", "n", () -> 1_000L);
        HttpMetricsFilter filter = new HttpMetricsFilter(monitor);

        filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/nodes"), new MockHttpServletResponse(),
                (req, res) -> ((MockHttpServletResponse) res).setStatus(200));
        filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/nodes"), new MockHttpServletResponse(),
                (req, res) -> ((MockHttpServletResponse) res).setStatus(403));
        filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/nodes"), new MockHttpServletResponse(),
                (req, res) -> ((MockHttpServletResponse) res).setStatus(500));

        SelfMonitor.Snapshot s = monitor.snapshot();
        assertEquals(3, s.http.requests);
        assertEquals(2, s.http.errors);
    }

    @Test
    void countsRequestEvenWhenChainThrows() {
        SelfMonitor monitor = new SelfMonitor("v", "n", () -> 1_000L);
        HttpMetricsFilter filter = new HttpMetricsFilter(monitor);

        try {
            filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/nodes"), new MockHttpServletResponse(),
                    (req, res) -> {
                        throw new IllegalStateException("boom");
                    });
        } catch (Exception ignored) {
        }
        assertEquals(1, monitor.snapshot().http.requests);
    }
}
