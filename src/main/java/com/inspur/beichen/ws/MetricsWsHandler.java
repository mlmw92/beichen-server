package com.inspur.beichen.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.metrics.Series;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.net.URI;
import java.util.*;
import java.util.concurrent.*;

@Component
public class MetricsWsHandler extends TextWebSocketHandler {

    private static final List<String> METRICS = List.of(
            "cpu_usage", "mem_used_percent", "disk_used_percent", "swap_used_percent",
            "network_recv_rate", "network_sent_rate", "network_recv_total", "network_sent_total",
            "load1", "load5", "load15", "disk_read_rate", "disk_write_rate");

    private static final Set<String> SUM_METRICS = Set.of(
            "network_recv_rate", "network_sent_rate", "network_recv_total", "network_sent_total");

    private final VmQueryClient vm;
    private final NodeRegistry nodes;
    private final ObjectMapper om = new ObjectMapper();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
    private final Map<String, ScheduledFuture<?>> tasks = new ConcurrentHashMap<>();

    public MetricsWsHandler(VmQueryClient vm, NodeRegistry nodes) {
        this.vm = vm;
        this.nodes = nodes;
    }

    @jakarta.annotation.PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        URI uri = session.getUri();
        if (uri == null || !sameOrigin(session.getHandshakeHeaders().getOrigin(),
                session.getHandshakeHeaders().getFirst("Host"))) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        Map<String, String> query = parseQuery(uri.getRawQuery());
        if (!"metrics".equals(query.get("topic")) || query.get("node") == null) {
            session.close(CloseStatus.BAD_DATA);
            return;
        }
        String node = query.get("node");
        Object principal = session.getAttributes().get(PrincipalHandshakeInterceptor.ATTR);
        if (principal instanceof AuthPrincipal p && !p.isGlobal()) {
            Node n = nodes.get(node).orElse(null);
            if (n == null || !p.canAccessGroup(n.group)) {
                session.close(CloseStatus.POLICY_VIOLATION);
                return;
            }
        }
        ScheduledFuture<?> task = scheduler.scheduleAtFixedRate(
                () -> push(session, node), 0, 1, TimeUnit.SECONDS);
        tasks.put(session.getId(), task);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        ScheduledFuture<?> task = tasks.remove(session.getId());
        if (task != null) {
            task.cancel(false);
        }
    }

    private void push(WebSocketSession session, String node) {
        if (!session.isOpen()) {
            return;
        }
        List<Series> series = new ArrayList<>();
        for (String name : METRICS) {
            try {
                if ("disk_used_percent".equals(name)) {
                    Series s = diskUsage(node);
                    if (s != null) series.add(s);
                } else if (SUM_METRICS.contains(name)) {
                    Series s = sumLatest(node, name);
                    if (s != null) series.add(s);
                } else {
                    List<Series> s = vm.queryInstant(node, name, Map.of());
                    if (!s.isEmpty() && !s.get(0).points().isEmpty()) {
                        Series first = s.get(0);
                        first.labels().put("__name__", name);
                        series.add(first);
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
        if (series.isEmpty()) {
            return;
        }
        try {
            session.sendMessage(new TextMessage(om.writeValueAsString(payload(node, series))));
        } catch (Exception e) {
            try {
                session.close(CloseStatus.SERVER_ERROR);
            } catch (Exception ignored) {
            }
        }
    }

    private Series sumLatest(String node, String name) {
        List<Series> all = vm.queryInstant(node, name, Map.of());
        double sum = 0;
        long ts = 0;
        boolean found = false;
        for (Series s : all) {
            if (s.points() == null || s.points().isEmpty()) continue;
            var p = s.points().get(s.points().size() - 1);
            sum += p.value();
            ts = Math.max(ts, p.timestamp());
            found = true;
        }
        if (!found) return null;
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("__name__", name);
        return new Series(labels, List.of(new com.inspur.beichen.metrics.Point(ts, sum)));
    }

    private Series diskUsage(String node) {
        List<Series> totals = vm.queryInstant(node, "disk_total", Map.of());
        List<Series> used = vm.queryInstant(node, "disk_used", Map.of());
        double total = 0;
        double usedValue = 0;
        long ts = 0;
        boolean found = false;
        for (Series s : totals) {
            if (s.points() == null || s.points().isEmpty()) continue;
            var p = s.points().get(s.points().size() - 1);
            total += p.value();
            ts = Math.max(ts, p.timestamp());
            found = true;
        }
        for (Series s : used) {
            if (s.points() == null || s.points().isEmpty()) continue;
            var p = s.points().get(s.points().size() - 1);
            usedValue += p.value();
            ts = Math.max(ts, p.timestamp());
        }
        if (!found || total <= 0) return null;
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("__name__", "disk_used_percent");
        return new Series(labels, List.of(new com.inspur.beichen.metrics.Point(
                ts, Math.round(usedValue / total * 10000.0) / 100.0)));
    }

    public static boolean sameOrigin(String origin, String host) {        if (origin == null || origin.isBlank()) {
            return true;
        }
        try {
            return URI.create(origin).getAuthority().equals(host);
        } catch (Exception e) {
            return false;
        }
    }

    public static Map<String, Object> payload(String node, List<Series> series) {
        List<Map<String, Object>> data = new ArrayList<>();
        for (Series s : series) {
            if (s.points().isEmpty()) {
                continue;
            }
            var p = s.points().get(s.points().size() - 1);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", s.labels().get("__name__"));
            item.put("value", p.value());
            item.put("timestamp", p.timestamp());
            data.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "metrics");
        body.put("node", node);
        body.put("data", data);
        return body;
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> out = new HashMap<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String pair : raw.split("&")) {
            int i = pair.indexOf('=');
            if (i > 0) {
                out.put(java.net.URLDecoder.decode(pair.substring(0, i), java.nio.charset.StandardCharsets.UTF_8),
                        java.net.URLDecoder.decode(pair.substring(i + 1), java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        return out;
    }
}
