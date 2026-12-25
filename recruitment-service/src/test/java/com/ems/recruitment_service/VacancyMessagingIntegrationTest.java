package com.ems.recruitment_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.ems.common.event.EventEnvelope;
import com.ems.common.messaging.RabbitTopologyConfig;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

@SpringBootTest(properties = {"spring.config.import=", "ems.outbox.poll-interval=200ms", "ems.storage.enabled=false"})
@ActiveProfiles("test")
@Testcontainers
class VacancyMessagingIntegrationTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17").withDatabaseName("vacancy_events");

    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:4-management");

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", DB::getJdbcUrl);
        properties.add("spring.datasource.username", DB::getUsername);
        properties.add("spring.datasource.password", DB::getPassword);
        properties.add("spring.rabbitmq.host", RABBIT::getHost);
        properties.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
        properties.add("spring.rabbitmq.username", RABBIT::getAdminUsername);
        properties.add("spring.rabbitmq.password", RABBIT::getAdminPassword);
    }

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    RabbitAdmin admin;

    @Autowired
    VacancyService vacancies;

    @Autowired
    DepartmentProjection departments;

    @Test
    void consumesDepartmentEventsAndPublishesVacancyEvents() {
        var probe = new AnonymousQueue();
        admin.declareQueue(probe);
        admin.declareBinding(BindingBuilder.bind(probe)
                .to(new TopicExchange(RabbitTopologyConfig.EVENTS_EXCHANGE))
                .with("vacancy.*"));

        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() ->
                        assertThat(admin.getQueueProperties("recruitment.q")).isNotNull());
        rabbit.convertAndSend(
                RabbitTopologyConfig.EVENTS_EXCHANGE,
                "department.created",
                EventEnvelope.of("department.created", Map.of("departmentId", 5, "departmentName", "Design")));
        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(departments.active()).hasSize(1));

        var draft = vacancies.create(
                1,
                new Models.VacancyInput(
                        null,
                        "Designer",
                        "Design things",
                        5L,
                        "Remote",
                        Models.EmploymentType.CONTRACT,
                        1,
                        java.time.LocalDate.now().plusDays(10)));
        vacancies.open(1, draft.id(), 0);
        var message = rabbit.receive(probe.getName(), 30_000);
        assertThat(message).isNotNull();
        assertThat(new String(message.getBody()))
                .contains("vacancy.opened", draft.id().toString())
                .doesNotContain("Design things");
    }
}
