package com.ems.leave_service.e2e;

import com.ems.leave_service.LeaveServiceApplication;
import com.ems.leave_service.request.WorkflowFaults;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Runs the real leave-service for the browser end-to-end suite, plus one test-only hook: a loopback
 * HTTP listener that arms {@link WorkflowFaults#failCalendar} so the suite can force an approval to
 * fail and observe the compensation (docs/testing.md).
 *
 * <p>Lives in test sources so it never ships. The hook listens on its own 127.0.0.1 port, outside
 * Spring's web server, so the gateway cannot route to it. It refuses to start unless {@code
 * EMS_E2E=true} and the datasource is the disposable e2e Postgres ({@code EMS_E2E_DB_PORT}, default
 * 55432, on localhost). WorkflowFaults itself is inert outside the test and development profiles.
 */
public final class E2eLeaveServer {
    private static final Pattern CALENDAR = Pattern.compile("^/faults/calendar/([0-9a-fA-F-]{36})$");

    private E2eLeaveServer() {}

    public static void main(String[] args) throws Exception {
        if (!"true".equals(System.getenv("EMS_E2E"))) {
            throw new IllegalStateException("E2eLeaveServer runs only with EMS_E2E=true");
        }
        String db = System.getenv().getOrDefault("DB_URL", "");
        String port = System.getenv().getOrDefault("EMS_E2E_DB_PORT", "55432");
        if (!db.startsWith("jdbc:postgresql://127.0.0.1:" + port + "/")
                && !db.startsWith("jdbc:postgresql://localhost:" + port + "/")) {
            throw new IllegalStateException("E2eLeaveServer refuses a datasource outside the e2e Postgres: " + db);
        }

        ConfigurableApplicationContext context = SpringApplication.run(LeaveServiceApplication.class, args);
        WorkflowFaults faults = context.getBean(WorkflowFaults.class);

        int hookPort = Integer.parseInt(System.getenv().getOrDefault("E2E_FAULT_PORT", "28185"));
        HttpServer hook = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), hookPort), 0);
        hook.createContext("/faults/calendar/", exchange -> {
            var match = CALENDAR.matcher(exchange.getRequestURI().getPath());
            int status;
            String body;
            if (!"POST".equals(exchange.getRequestMethod())) {
                status = 405;
                body = "POST only";
            } else if (!match.matches()) {
                status = 400;
                body = "expected /faults/calendar/{requestId}";
            } else {
                faults.failCalendar(UUID.fromString(match.group(1)));
                status = 204;
                body = "";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        hook.start();
        context.addApplicationListener((org.springframework.context.event.ContextClosedEvent event) -> hook.stop(0));
    }
}
