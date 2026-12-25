package com.ems.engagement_service;

import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** The configured display zone. An invalid zone fails startup instead of shifting every date. */
@Component
public class EngagementSettings {
    private final ZoneId zone;

    public EngagementSettings(@Value("${ems.engagement.timezone:Asia/Colombo}") String timezone) {
        this.zone = ZoneId.of(timezone);
    }

    public ZoneId zone() {
        return zone;
    }
}
