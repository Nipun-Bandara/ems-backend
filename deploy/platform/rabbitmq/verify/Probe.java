import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.AuthenticationFailureException;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.ShutdownSignalException;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

/**
 * Test-only AMQP probe for verify.sh (never used by an environment). Connects like a service does
 * (AMQPS, CA-verified, hostname-checked) with the login in $AMQP_CREDENTIALS_DIR and prints one
 * line: "OK ...", "DENIED <code> <text>" (exit 3) or "ERROR <type>: <message>" (exit 4).
 *
 * <pre>
 *   connect
 *   publish EXCHANGE ROUTING_KEY COUNT TYPE     persistent EventEnvelope-shaped messages, confirmed
 *   get QUEUE                                   take one message (acked)
 *   declare QUEUE                               durable queue, no arguments (as QueueFactory)
 *   declare-classic QUEUE                       durable classic queue (x-queue-type=classic)
 *   bind QUEUE EXCHANGE KEY
 *   copy SOURCE TARGET                          copy every message of SOURCE into queue TARGET (originals stay)
 *   move SOURCE TARGET                          move every message of SOURCE into queue TARGET (confirm, then ack)
 *   drain SOURCE EXCHANGE KEY TARGET_VHOST      move every message of SOURCE to EXCHANGE/KEY in another vhost
 * </pre>
 */
public final class Probe {

    public static void main(String[] args) {
        try {
            System.out.println(run(args));
        } catch (ShutdownSignalException e) {
            denied(e, e);
        } catch (AuthenticationFailureException e) {
            System.out.println("DENIED 403 authentication " + e.getMessage());
            System.exit(3);
        } catch (IOException e) {
            if (e.getCause() instanceof ShutdownSignalException s) {
                denied(s, e);
            }
            error(e);
        } catch (Exception e) {
            error(e);
        }
    }

    private static String run(String[] a) throws Exception {
        String vhost = System.getenv("AMQP_VHOST");
        try (Connection c = connect(vhost); Channel ch = c.createChannel()) {
            switch (a[0]) {
                case "connect" -> {
                    return "OK connected as " + c.getClientProperties().getOrDefault("connection_name", "") + " to " + vhost
                            + " node=" + c.getServerProperties().get("cluster_name");
                }
                case "publish" -> {
                    int count = Integer.parseInt(a[3]);
                    ch.confirmSelect();
                    long start = System.nanoTime();
                    for (int i = 0; i < count; i++) {
                        String body = "{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"" + a[4]
                                + "\",\"occurredAt\":\"" + Instant.now() + "\",\"payload\":{\"n\":" + i + "}}";
                        AMQP.BasicProperties props = new AMQP.BasicProperties.Builder()
                                .contentType("application/json").deliveryMode(2).messageId(UUID.randomUUID().toString()).build();
                        ch.basicPublish(a[1], a[2], true, props, body.getBytes(StandardCharsets.UTF_8));
                    }
                    ch.waitForConfirmsOrDie(30_000);
                    return "OK published " + count + " confirmed in " + (System.nanoTime() - start) / 1_000_000 + "ms";
                }
                case "get" -> {
                    GetResponse r = ch.basicGet(a[1], true);
                    return "OK " + (r == null ? "empty" : new String(r.getBody(), StandardCharsets.UTF_8));
                }
                case "declare" -> {
                    ch.queueDeclare(a[1], true, false, false, null);
                    return "OK declared " + a[1];
                }
                case "declare-classic" -> {
                    ch.queueDeclare(a[1], true, false, false, Map.of("x-queue-type", "classic"));
                    return "OK declared classic " + a[1];
                }
                case "bind" -> {
                    ch.queueBind(a[1], a[2], a[3]);
                    return "OK bound " + a[1];
                }
                case "copy", "move" -> {
                    boolean move = a[0].equals("move");
                    ch.confirmSelect();
                    List<GetResponse> held = new ArrayList<>();
                    GetResponse r;
                    while ((r = ch.basicGet(a[1], false)) != null) {
                        ch.basicPublish("", a[2], true, r.getProps(), r.getBody());
                        ch.waitForConfirmsOrDie(10_000);
                        if (move) {
                            ch.basicAck(r.getEnvelope().getDeliveryTag(), false);
                        } else {
                            held.add(r);
                        }
                    }
                    if (!held.isEmpty()) {
                        ch.basicNack(held.getLast().getEnvelope().getDeliveryTag(), true, true);
                    }
                    return "OK " + a[0] + " " + (move ? "done" : held.size());
                }
                case "drain" -> {
                    int moved = 0;
                    try (Connection target = connect(a[4]); Channel out = target.createChannel()) {
                        out.confirmSelect();
                        GetResponse r;
                        while ((r = ch.basicGet(a[1], false)) != null) {
                            out.basicPublish(a[2], a[3], true, r.getProps(), r.getBody());
                            out.waitForConfirmsOrDie(10_000);
                            ch.basicAck(r.getEnvelope().getDeliveryTag(), false);
                            moved++;
                        }
                    }
                    return "OK drained " + moved;
                }
                default -> throw new IllegalArgumentException("unknown command " + a[0]);
            }
        }
    }

    private static Connection connect(String vhost) throws IOException, TimeoutException {
        try {
            ConnectionFactory f = new ConnectionFactory();
            f.setHost(System.getenv("AMQP_HOST"));
            f.setPort(Integer.parseInt(System.getenv().getOrDefault("AMQP_PORT", "5671")));
            f.setVirtualHost(vhost);
            Path creds = Path.of(System.getenv("AMQP_CREDENTIALS_DIR"));
            f.setUsername(Files.readString(creds.resolve("username")).strip());
            f.setPassword(Files.readString(creds.resolve("password")).strip());
            f.setConnectionTimeout(5_000);
            f.setAutomaticRecoveryEnabled(false);
            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            try (InputStream in = Files.newInputStream(Path.of(System.getenv("AMQP_CA_FILE")))) {
                trust.setCertificateEntry("ca", CertificateFactory.getInstance("X.509").generateCertificate(in));
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(trust);
            SSLContext tls = SSLContext.getInstance("TLSv1.3");
            tls.init(null, tmf.getTrustManagers(), null);
            f.useSslProtocol(tls);
            f.enableHostnameVerification();
            return f.newConnection("verify-probe");
        } catch (IOException | TimeoutException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    private static void denied(ShutdownSignalException s, Exception e) {
        String reason = s != null && s.getReason() != null ? s.getReason().toString() : e.getMessage();
        System.out.println("DENIED " + reason);
        System.exit(3);
    }

    private static void error(Exception e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        System.out.println("ERROR " + root.getClass().getSimpleName() + ": " + root.getMessage());
        System.exit(4);
    }
}
