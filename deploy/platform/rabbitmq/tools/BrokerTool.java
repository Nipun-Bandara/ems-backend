import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parked-message inspection and replay for one EMS environment (docs/rabbitmq.md#replay).
 * Started by tools/replay-parked.sh inside the broker namespace, as the restricted ems-replay
 * login (read on *.parked, write on ems.events, nothing else), over AMQPS verified against the
 * environment CA.
 *
 * <pre>
 *   inspect QUEUE [MAX]                         list parked messages; changes nothing
 *   replay  QUEUE (EVENT_ID... | --all) [--max N] [--dry-run]
 * </pre>
 *
 * A replay republishes the message unchanged (body, properties, headers) to ems.events with
 * routing key {@code <service>.retry}, the key the service's own retry loop uses, so it reaches
 * that service's work queue only and no other subscriber sees the event again. The parked copy
 * is acknowledged only after the broker confirms the republished one: a failure at any point
 * leaves the message parked, and the worst case (a crash between confirm and ack) is one extra
 * delivery, which the consumer's processed_event deduplication (@IdempotentConsumer) absorbs.
 *
 * Every line on stdout is one JSON audit record.
 */
public final class BrokerTool {

    private static final String EVENTS_EXCHANGE = "ems.events";
    private static final Pattern PARKED = Pattern.compile("^([a-z]+(?:\\.[a-z]+)*)\\.parked$");
    private static final Pattern EVENT_ID = Pattern.compile("\"eventId\"\\s*:\\s*\"([0-9a-fA-F-]{36})\"");
    private static final Pattern TYPE = Pattern.compile("\"type\"\\s*:\\s*\"([^\"]{1,200})\"");

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            usage();
        }
        String command = args[0];
        String queue = args[1];
        Matcher parked = PARKED.matcher(queue);
        if (!parked.matches()) {
            fail("only <service>.parked queues can be inspected or replayed: " + queue);
        }
        try (Connection connection = connect(); Channel channel = connection.createChannel()) {
            switch (command) {
                case "inspect" -> inspect(channel, queue, args.length > 2 ? Integer.parseInt(args[2]) : 50);
                case "replay" -> replay(channel, queue, parked.group(1) + ".retry", List.of(args).subList(2, args.length));
                default -> usage();
            }
        }
    }

    private static void inspect(Channel channel, String queue, int max) throws Exception {
        List<GetResponse> held = new ArrayList<>();
        try {
            for (int i = 0; i < max; i++) {
                GetResponse response = channel.basicGet(queue, false);
                if (response == null) {
                    break;
                }
                held.add(response);
                audit("inspected", queue, response, Map.of("position", i + 1));
            }
        } finally {
            requeue(channel, held);
        }
        audit("inspect-summary", queue, null, Map.of("shown", held.size()));
    }

    private static void replay(Channel channel, String queue, String routingKey, List<String> rest) throws Exception {
        boolean all = rest.contains("--all");
        boolean dryRun = rest.contains("--dry-run");
        int max = 1000;
        List<String> wanted = new ArrayList<>();
        for (int i = 0; i < rest.size(); i++) {
            String arg = rest.get(i);
            if (arg.equals("--max")) {
                max = Integer.parseInt(rest.get(++i));
            } else if (!arg.startsWith("--")) {
                wanted.add(arg.toLowerCase());
            }
        }
        if (all == !wanted.isEmpty()) {
            fail("replay needs either event ids or --all, not both");
        }
        String replayId = UUID.randomUUID().toString();
        String operator = env("REPLAY_OPERATOR", "unknown");
        String reason = env("REPLAY_REASON", "");
        if (reason.isBlank()) {
            fail("REPLAY_REASON is required");
        }

        channel.confirmSelect();
        AtomicBoolean returned = new AtomicBoolean();
        channel.addReturnListener(r -> returned.set(true));

        List<GetResponse> skipped = new ArrayList<>();
        int replayed = 0;
        int scanned = 0;
        try {
            Integer remaining = null;
            while (scanned < max && (remaining == null || scanned < remaining + 1)) {
                GetResponse response = channel.basicGet(queue, false);
                if (response == null) {
                    break;
                }
                scanned++;
                if (remaining == null) {
                    // Messages parked while this runs are left for the next run.
                    remaining = response.getMessageCount();
                }
                String eventId = match(EVENT_ID, response.getBody());
                if (!all && (eventId == null || !wanted.contains(eventId.toLowerCase()))) {
                    skipped.add(response);
                    continue;
                }
                if (dryRun) {
                    skipped.add(response);
                    audit("would-replay", queue, response, Map.of("replayId", replayId, "routingKey", routingKey));
                    continue;
                }
                AMQP.BasicProperties props = response.getProps();
                Map<String, Object> headers = new HashMap<>(props.getHeaders() == null ? Map.of() : props.getHeaders());
                long previous = headers.get("x-ems-replay-count") instanceof Number n ? n.longValue() : 0;
                headers.put("x-ems-replay-id", replayId);
                headers.put("x-ems-replayed-at", Instant.now().toString());
                headers.put("x-ems-replayed-by", operator);
                headers.put("x-ems-replay-reason", reason);
                headers.put("x-ems-replay-count", previous + 1);
                returned.set(false);
                channel.basicPublish(EVENTS_EXCHANGE, routingKey, true, props.builder().headers(headers).build(), response.getBody());
                // Throws (and leaves the parked copy in place) unless the broker confirms.
                channel.waitForConfirmsOrDie(10_000);
                if (returned.get()) {
                    skipped.add(response);
                    requeue(channel, skipped);
                    skipped.clear();
                    fail("ems.events has no binding for " + routingKey + "; is the service's queue declared? Nothing was acknowledged.");
                }
                channel.basicAck(response.getEnvelope().getDeliveryTag(), false);
                replayed++;
                audit("replayed", queue, response, Map.of("replayId", replayId, "routingKey", routingKey));
                if (!all) {
                    wanted.remove(eventId.toLowerCase());
                    if (wanted.isEmpty()) {
                        break;
                    }
                }
            }
        } finally {
            requeue(channel, skipped);
        }
        Map<String, Object> summary = new HashMap<>();
        summary.put("replayId", replayId);
        summary.put("replayed", replayed);
        summary.put("scanned", scanned);
        summary.put("dryRun", dryRun);
        summary.put("notFound", wanted);
        audit("replay-summary", queue, null, summary);
        if (!all && !wanted.isEmpty() && !dryRun) {
            System.exit(3);
        }
    }

    private static void requeue(Channel channel, List<GetResponse> held) throws Exception {
        if (!held.isEmpty() && channel.isOpen()) {
            long last = held.stream().mapToLong(r -> r.getEnvelope().getDeliveryTag()).max().orElseThrow();
            channel.basicNack(last, true, true);
            held.clear();
        }
    }

    private static Connection connect() throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(env("AMQP_HOST", null));
        factory.setPort(Integer.parseInt(env("AMQP_PORT", "5671")));
        factory.setVirtualHost(env("AMQP_VHOST", null));
        factory.setUsername(Files.readString(Path.of(env("AMQP_CREDENTIALS_DIR", null), "username")).strip());
        factory.setPassword(Files.readString(Path.of(env("AMQP_CREDENTIALS_DIR", null), "password")).strip());
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        try (InputStream in = Files.newInputStream(Path.of(env("AMQP_CA_FILE", null)))) {
            trust.setCertificateEntry("ems-rabbitmq-ca", CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trust);
        SSLContext tls = SSLContext.getInstance("TLSv1.3");
        tls.init(null, tmf.getTrustManagers(), null);
        factory.useSslProtocol(tls);
        factory.enableHostnameVerification();
        factory.setAutomaticRecoveryEnabled(false);
        return factory.newConnection("ems-broker-tool");
    }

    private static void audit(String action, String queue, GetResponse response, Map<String, ?> extra) {
        StringBuilder json = new StringBuilder("{");
        field(json, "at", Instant.now().toString());
        field(json, "action", action);
        field(json, "queue", queue);
        if (response != null) {
            AMQP.BasicProperties props = response.getProps();
            Map<String, Object> headers = props.getHeaders() == null ? Map.of() : props.getHeaders();
            field(json, "eventId", match(EVENT_ID, response.getBody()));
            field(json, "type", match(TYPE, response.getBody()));
            field(json, "messageId", props.getMessageId());
            field(json, "correlationId", props.getCorrelationId());
            field(json, "originalRoutingKey", str(headers.get("x-original-routingKey")));
            field(json, "error", truncate(str(headers.get("x-exception-message")), 300));
            field(json, "previousReplays", str(headers.get("x-ems-replay-count")));
            field(json, "bytes", String.valueOf(response.getBody().length));
        }
        extra.forEach((k, v) -> field(json, k, String.valueOf(v)));
        json.setLength(json.length() - 1);
        System.out.println(json.append('}'));
    }

    private static void field(StringBuilder json, String name, String value) {
        if (value == null) {
            return;
        }
        json.append('"').append(name).append("\":\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> json.append("\\\"");
                case '\\' -> json.append("\\\\");
                default -> {
                    if (c < 0x20) {
                        json.append(String.format("\\u%04x", (int) c));
                    } else {
                        json.append(c);
                    }
                }
            }
        }
        json.append("\",");
    }

    private static String match(Pattern pattern, byte[] body) {
        Matcher m = pattern.matcher(new String(body, StandardCharsets.UTF_8));
        return m.find() ? m.group(1) : null;
    }

    private static String str(Object value) {
        return value == null ? null : value.toString();
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max) + "...";
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            if (fallback == null) {
                fail(name + " is not set");
            }
            return fallback;
        }
        return value;
    }

    private static void usage() {
        fail("usage: inspect QUEUE [MAX] | replay QUEUE (EVENT_ID... | --all) [--max N] [--dry-run]");
    }

    private static void fail(String message) {
        System.err.println("broker-tool: " + message);
        System.exit(2);
    }
}
