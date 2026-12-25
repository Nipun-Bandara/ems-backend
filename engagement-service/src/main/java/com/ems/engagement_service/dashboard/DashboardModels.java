package com.ems.engagement_service.dashboard;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * GET /api/engagement/dashboard/me. A card is null when its source has never been initialized
 * (see {@link Freshness}); a number inside a card is a real count, never a placeholder zero.
 */
public final class DashboardModels {
    private DashboardModels() {}

    public enum SourceStatus {
        /** Initialized and heard from within the staleness window. */
        FRESH,
        /** Initialized, but no heartbeat or event within the window: last known values, may be out of date. */
        STALE,
        /** Initialized; a rebuild is running and values may still change. */
        REBUILDING,
        /** Never completed a rebuild: no trustworthy values exist, so its cards are null. */
        UNINITIALIZED
    }

    public record Progress(long received, Long total) {}

    public record Freshness(
            String source,
            SourceStatus status,
            Instant lastHeardAt,
            Instant updatedAt,
            Instant initializedAt,
            Progress rebuild) {}

    public record Balance(
            String typeId,
            String typeName,
            int year,
            String entitlement,
            String adjustments,
            String taken,
            String reserved,
            String available) {}

    public record LeavePeriod(LocalDate startDate, LocalDate endDate) {}

    /** pending: awaiting the approver; finalizing: approved, balance/calendar steps still running. */
    public record LeaveCard(
            int year,
            List<Balance> balances,
            int pending,
            int finalizing,
            int upcomingApproved,
            LeavePeriod nextApproved) {}

    public record TimesheetCard(int submitted, int returned) {}

    public record Amount(String currency, String total) {}

    public record ClaimCard(int submitted, List<Amount> submittedTotals) {}

    public record VacancyCard(int open) {}

    /** Each count is null when that source is uninitialized, otherwise items awaiting the caller. */
    public record ReviewCard(Integer leave, Integer timesheets, Integer claims) {}

    public record UpcomingEvent(
            UUID id, String title, Instant startsAt, Instant endsAt, String location, boolean going) {}

    public record EventCard(int upcoming, int going, List<UpcomingEvent> next) {}

    public record GoalCard(int activeGoals, int overdueGoals, int openTodos, int overdueTodos, int dueToday) {}

    public record Dashboard(
            Instant generatedAt,
            String timezone,
            LocalDate today,
            List<Freshness> sources,
            LeaveCard leave,
            TimesheetCard timesheets,
            ClaimCard claims,
            ReviewCard reviews,
            VacancyCard vacancies,
            EventCard events,
            GoalCard goals) {}
}
