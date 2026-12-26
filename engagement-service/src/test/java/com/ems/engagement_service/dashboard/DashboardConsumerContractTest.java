package com.ems.engagement_service.dashboard;

import static org.assertj.core.api.Assertions.assertThat;

import com.ems.common.contract.EventContract;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import tools.jackson.databind.json.JsonMapper;

/**
 * Consumer side of leave.approved / leave.balance.restored for the dashboard
 * (contracts/consumers/engagement-service.dashboard.json): every checked-in fixture, read back
 * from its broker bytes, maps to the dashboard row the snapshot describes. Redelivery is handled
 * by {@code @IdempotentConsumer("engagement.dashboard")} on {@link DashboardProjector#apply},
 * covered by DashboardMessagingIntegrationTest.
 */
class DashboardConsumerContractTest {
    final JsonMapper json = JsonMapper.builder().build();
    final DashboardProjector projector = new DashboardProjector(null, json, null);
    final JacksonJsonMessageConverter converter = new JacksonJsonMessageConverter(json);

    @Test
    void everyLeaveFixtureMapsToItsDashboardRow() {
        for (String type : List.of("leave.approved", "leave.balance.restored")) {
            EventContract.of(type, 1).fixtures().forEach((name, fixture) -> {
                var event = EventContract.fromWire(converter, EventContract.bytes(fixture));
                var item = projector.live(event.type(), event.payload());
                var r = fixture.at("/payload/request");
                assertThat(item).as(type + "/" + name).isNotNull();
                assertThat(item.id()).isEqualTo(r.path("id").asString());
                assertThat(item.owner()).isEqualTo(r.path("employeeId").asLong());
                assertThat(item.status()).isEqualTo(r.path("status").asString());
                assertThat(item.version()).isEqualTo(r.path("version").asLong());
                assertThat(item.data())
                        .containsEntry("startDate", r.path("startDate").asString())
                        .containsEntry("endDate", r.path("endDate").asString())
                        .containsEntry("dayFraction", r.path("dayFraction").asString())
                        .containsEntry(
                                "calculatedDays", r.path("calculatedDays").asString())
                        .doesNotContainKey("futureOptional")
                        .doesNotContainKey("reason");
            });
        }
    }
}
