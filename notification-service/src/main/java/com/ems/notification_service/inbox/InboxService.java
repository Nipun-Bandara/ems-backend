package com.ems.notification_service.inbox;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * The caller's own notifications. Every statement filters on the recipient taken from the
 * gateway identity, so another user's notification is indistinguishable from a missing one (404).
 */
@Service
public class InboxService {
    public record Notification(
            UUID id,
            String kind,
            String title,
            String body,
            String targetPath,
            Instant occurredAt,
            Instant createdAt,
            Instant readAt) {}

    public record NotificationPage(List<Notification> items, int page, int limit, long total, boolean hasNext) {}

    public record UnreadCount(long unread) {}

    public record ReadAll(int updated) {}

    private static final String COLUMNS = "id,kind,title,body,target_path,occurred_at,created_at,read_at";

    private final JdbcTemplate jdbc;

    public InboxService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public NotificationPage list(long user, int page, int limit, boolean unreadOnly) {
        if (page < 0 || page > 10_000 || limit < 1 || limit > 100)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "page must be 0-10000 and limit 1-100");
        String filter = unreadOnly ? " AND read_at IS NULL" : "";
        long total = jdbc.queryForObject(
                "SELECT count(*) FROM user_notification WHERE recipient_user_id=?" + filter, Long.class, user);
        var items = jdbc.query(
                "SELECT " + COLUMNS + " FROM user_notification WHERE recipient_user_id=?" + filter
                        + " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?",
                InboxService::map,
                user,
                limit,
                (long) page * limit);
        return new NotificationPage(items, page, limit, total, (long) (page + 1) * limit < total);
    }

    @Transactional(readOnly = true)
    public UnreadCount unread(long user) {
        return new UnreadCount(jdbc.queryForObject(
                "SELECT count(*) FROM user_notification WHERE recipient_user_id=? AND read_at IS NULL",
                Long.class,
                user));
    }

    /** Idempotent: the first read time is kept. */
    @Transactional
    public Notification markRead(long user, UUID id) {
        jdbc.update(
                "UPDATE user_notification SET read_at=now() WHERE id=? AND recipient_user_id=? AND read_at IS NULL",
                id,
                user);
        var rows = jdbc.query(
                "SELECT " + COLUMNS + " FROM user_notification WHERE id=? AND recipient_user_id=?",
                InboxService::map,
                id,
                user);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Notification not found");
        return rows.getFirst();
    }

    /**
     * Marks what the caller had seen as read. {@code before} (default: now) keeps a notification
     * that arrived after the list was loaded unread.
     */
    @Transactional
    public ReadAll markAllRead(long user, Instant before) {
        Instant upTo = before == null ? Instant.now() : before;
        return new ReadAll(jdbc.update(
                "UPDATE user_notification SET read_at=now() WHERE recipient_user_id=? AND read_at IS NULL AND created_at<=?",
                user,
                Timestamp.from(upTo)));
    }

    private static Notification map(ResultSet r, int n) throws SQLException {
        Timestamp read = r.getTimestamp("read_at");
        return new Notification(
                r.getObject("id", UUID.class),
                r.getString("kind"),
                r.getString("title"),
                r.getString("body"),
                r.getString("target_path"),
                r.getTimestamp("occurred_at").toInstant(),
                r.getTimestamp("created_at").toInstant(),
                read == null ? null : read.toInstant());
    }
}
