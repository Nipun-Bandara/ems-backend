package com.ems.employee_service.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.ems.common.contract.EventContract;
import com.ems.employee_service.event.UserAssignmentUpdatedPayload;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.time.Instant;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import tools.jackson.databind.json.JsonMapper;

/**
 * Consumer side of user.assignment.updated for employee-service
 * (contracts/consumers/employee-service.assignment.json). EmployeeProfileHandler turns the
 * payload into {@link UserAssignmentUpdatedPayload} and validates it before touching the
 * database; this runs that same step on every checked-in fixture, read back from its broker
 * bytes. Redelivery is covered by EmployeeProfileIntegrationTest.
 */
class AssignmentConsumerContractTest {
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final jakarta.validation.ValidatorFactory FACTORY = Validation.buildDefaultValidatorFactory();
    static final Validator VALIDATOR = FACTORY.getValidator();

    @AfterAll
    static void close() {
        FACTORY.close();
    }

    @Test
    void everyFixtureDeserializesAndValidatesAsTheHandlerDoes() {
        var converter = new JacksonJsonMessageConverter(JSON);
        EventContract.of(UserAssignmentUpdatedPayload.TYPE, 1).fixtures().forEach((name, fixture) -> {
            var event = EventContract.fromWire(converter, EventContract.bytes(fixture));
            var payload = JSON.treeToValue(event.payload(), UserAssignmentUpdatedPayload.class);
            assertThat(VALIDATOR.validate(payload)).as(name).isEmpty();
            assertThat(payload.userId()).isEqualTo(fixture.at("/payload/userId").asLong());
            assertThat(payload.assignedAt())
                    .isEqualTo(Instant.parse(fixture.at("/payload/assignedAt").asString()));
            var department = fixture.at("/payload/departmentId");
            assertThat(payload.departmentId()).isEqualTo(department.isNull() ? null : department.asLong());
        });
    }
}
