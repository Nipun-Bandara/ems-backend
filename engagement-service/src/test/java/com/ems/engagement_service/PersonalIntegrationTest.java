package com.ems.engagement_service;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {"ems.messaging.enabled=false", "spring.config.import="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Testcontainers
class PersonalIntegrationTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17").withDatabaseName("personal_test");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", DB::getJdbcUrl);
        p.add("spring.datasource.username", DB::getUsername);
        p.add("spring.datasource.password", DB::getPassword);
    }

    static final long ANN = 201, BEN = 202, HR = 7;

    @Autowired
    MockMvc mvc;

    @Autowired
    JsonMapper json;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE legacy_import_record, todo, goal, outbox_event");
    }

    private ResultActions call(MockHttpServletRequestBuilder request, long user, Object body) throws Exception {
        return call(request, user, "EMPLOYEE", body);
    }

    private ResultActions call(MockHttpServletRequestBuilder request, long user, String role, Object body)
            throws Exception {
        request.header("X-User-Id", String.valueOf(user)).header("X-User-Roles", role);
        if (body != null)
            request.contentType(MediaType.APPLICATION_JSON)
                    .content(body instanceof String text ? text : json.writeValueAsString(body));
        return mvc.perform(request);
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private JsonNode goal(long user, String title, Object targetDate, Integer progress) throws Exception {
        var body = new LinkedHashMap<String, Object>();
        body.put("title", title);
        body.put("description", "Why it matters");
        body.put("targetDate", targetDate);
        body.put("progress", progress);
        return read(call(post("/api/engagement/goals"), user, body).andExpect(status().isCreated()));
    }

    private JsonNode todo(long user, String title, Object dueDate, Object goalId) throws Exception {
        var body = new LinkedHashMap<String, Object>();
        body.put("title", title);
        body.put("dueDate", dueDate);
        body.put("goalId", goalId);
        return read(call(post("/api/engagement/todos"), user, body).andExpect(status().isCreated()));
    }

    private Map<String, Object> goalUpdate(JsonNode goal, int progress, String status) {
        var body = new LinkedHashMap<String, Object>();
        body.put("version", goal.get("version").asLong());
        body.put("title", goal.get("title").asString());
        body.put("description", goal.get("description").asString());
        body.put(
                "targetDate",
                goal.get("targetDate").isNull() ? null : goal.get("targetDate").asString());
        body.put("progress", progress);
        body.put("status", status);
        return body;
    }

    private Map<String, Object> todoUpdate(JsonNode todo, boolean completed, Object goalId) {
        var body = new LinkedHashMap<String, Object>();
        body.put("version", todo.get("version").asLong());
        body.put("title", todo.get("title").asString());
        body.put(
                "dueDate",
                todo.get("dueDate").isNull() ? null : todo.get("dueDate").asString());
        body.put("completed", completed);
        body.put("goalId", goalId);
        return body;
    }

    private List<String> titles(JsonNode page) {
        return StreamSupport.stream(page.get("items").spliterator(), false)
                .map(n -> n.get("title").asString())
                .toList();
    }

    private List<String> outboxTypes() {
        return jdbc.queryForList("SELECT type FROM outbox_event ORDER BY created_at, id", String.class);
    }

    @Test
    void goalAndTodoLifecyclePersistsWithStableOrdering() throws Exception {
        var soon = LocalDate.now().plusDays(5).toString();
        var later = LocalDate.now().plusDays(30).toString();
        var learn = goal(ANN, "Learn Kotlin", later, 10);
        goal(ANN, "No date", null, null);
        var ship = goal(ANN, "Ship v2", soon, 0);
        assertThat(learn.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(learn.get("progress").asInt()).isEqualTo(10);
        assertThat(learn.get("version").asLong()).isZero();

        // Active goals by target date with undated last.
        var list = read(call(get("/api/engagement/goals"), ANN, null).andExpect(status().isOk()));
        assertThat(titles(list)).containsExactly("Ship v2", "Learn Kotlin", "No date");
        assertThat(list.get("hasNext").asBoolean()).isFalse();
        var paged = read(call(get("/api/engagement/goals?limit=2&page=1"), ANN, null));
        assertThat(titles(paged)).containsExactly("No date");
        assertThat(paged.get("hasPrevious").asBoolean()).isTrue();

        var linked = todo(ANN, "Read chapter 1", soon, learn.get("id").asString());
        todo(ANN, "Undated chore", null, null);
        var urgent = todo(ANN, "Book venue", LocalDate.now().plusDays(1).toString(), null);
        assertThat(linked.get("goalTitle").asString()).isEqualTo("Learn Kotlin");
        assertThat(linked.get("completed").asBoolean()).isFalse();

        // Complete a todo: it moves after open ones; version increments; event published once.
        var done = read(
                call(put("/api/engagement/todos/" + urgent.get("id").asString()), ANN, todoUpdate(urgent, true, null))
                        .andExpect(status().isOk()));
        assertThat(done.get("completed").asBoolean()).isTrue();
        assertThat(done.get("completedAt").isNull()).isFalse();
        assertThat(done.get("version").asLong()).isEqualTo(1);
        var todos = read(call(get("/api/engagement/todos"), ANN, null));
        assertThat(titles(todos)).containsExactly("Read chapter 1", "Undated chore", "Book venue");
        assertThat(titles(read(call(get("/api/engagement/todos?filter=OPEN"), ANN, null))))
                .containsExactly("Read chapter 1", "Undated chore");
        assertThat(titles(read(call(get("/api/engagement/todos?filter=DONE"), ANN, null))))
                .containsExactly("Book venue");
        assertThat(titles(read(call(
                        get("/api/engagement/todos?goalId=" + learn.get("id").asString()), ANN, null))))
                .containsExactly("Read chapter 1");

        // Goal counters follow its todos.
        var reread = read(call(get("/api/engagement/goals/" + learn.get("id").asString()), ANN, null));
        assertThat(reread.get("openTodos").asInt()).isEqualTo(1);

        // Progress edits publish nothing; completion forces 100 and publishes goal.completed.
        var progressed = read(
                call(put("/api/engagement/goals/" + learn.get("id").asString()), ANN, goalUpdate(learn, 60, "ACTIVE"))
                        .andExpect(status().isOk()));
        assertThat(progressed.get("progress").asInt()).isEqualTo(60);
        var completed = read(call(
                        put("/api/engagement/goals/" + learn.get("id").asString()),
                        ANN,
                        goalUpdate(progressed, 70, "COMPLETED"))
                .andExpect(status().isOk()));
        assertThat(completed.get("progress").asInt()).isEqualTo(100);
        assertThat(completed.get("completedAt").isNull()).isFalse();
        // Completed goals list after active ones; archived are hidden unless asked for.
        assertThat(titles(read(call(get("/api/engagement/goals"), ANN, null))))
                .containsExactly("Ship v2", "No date", "Learn Kotlin");
        call(put("/api/engagement/goals/" + ship.get("id").asString()), ANN, goalUpdate(ship, 0, "ARCHIVED"))
                .andExpect(status().isOk());
        assertThat(titles(read(call(get("/api/engagement/goals"), ANN, null))))
                .containsExactly("No date", "Learn Kotlin");
        assertThat(titles(read(call(get("/api/engagement/goals?status=ARCHIVED"), ANN, null))))
                .containsExactly("Ship v2");

        // Only lifecycle events, never one per edit, and no titles in payloads.
        assertThat(outboxTypes())
                .containsExactly(
                        "goal.created",
                        "goal.created",
                        "goal.created",
                        "todo.completed",
                        "goal.completed",
                        "goal.archived");
        var payload =
                jdbc.queryForObject("SELECT payload::text FROM outbox_event WHERE type='goal.completed'", String.class);
        assertThat(json.readTree(payload).propertyNames()).containsExactlyInAnyOrder("goalId", "userId", "occurredAt");

        // Deleting a goal keeps its todos, unlinked.
        var current = read(call(get("/api/engagement/goals/" + learn.get("id").asString()), ANN, null));
        call(
                        delete("/api/engagement/goals/" + learn.get("id").asString() + "?version="
                                + current.get("version").asLong()),
                        ANN,
                        null)
                .andExpect(status().isNoContent());
        var orphan = read(call(get("/api/engagement/todos/" + linked.get("id").asString()), ANN, null)
                .andExpect(status().isOk()));
        assertThat(orphan.get("goalId").isNull()).isTrue();
        call(get("/api/engagement/goals/" + learn.get("id").asString()), ANN, null)
                .andExpect(status().isNotFound());
    }

    @Test
    void otherUsersCannotReadUpdateDeleteOrLinkIncludingGuessedIds() throws Exception {
        var goal = goal(ANN, "Private goal", null, 20);
        var todo = todo(ANN, "Private todo", null, goal.get("id").asString());
        var goalId = goal.get("id").asString();
        var todoId = todo.get("id").asString();

        // Ben, and HR, see nothing of Ann's and get 404 for her ids, same as random ids.
        for (long other : new long[] {BEN, HR}) {
            String role = other == HR ? "HR_MANAGER" : "EMPLOYEE";
            assertThat(read(call(get("/api/engagement/goals"), other, role, null))
                            .get("items"))
                    .isEmpty();
            assertThat(read(call(get("/api/engagement/todos"), other, role, null))
                            .get("items"))
                    .isEmpty();
            assertThat(read(call(get("/api/engagement/todos?goalId=" + goalId), other, role, null))
                            .get("items"))
                    .isEmpty();
            call(get("/api/engagement/goals/" + goalId), other, role, null).andExpect(status().isNotFound());
            call(get("/api/engagement/todos/" + todoId), other, role, null).andExpect(status().isNotFound());
            call(put("/api/engagement/goals/" + goalId), other, role, goalUpdate(goal, 99, "ACTIVE"))
                    .andExpect(status().isNotFound());
            call(put("/api/engagement/todos/" + todoId), other, role, todoUpdate(todo, true, null))
                    .andExpect(status().isNotFound());
            call(delete("/api/engagement/goals/" + goalId + "?version=0"), other, role, null)
                    .andExpect(status().isNotFound());
            call(delete("/api/engagement/todos/" + todoId + "?version=0"), other, role, null)
                    .andExpect(status().isNotFound());
        }
        call(get("/api/engagement/goals/" + UUID.randomUUID()), BEN, null).andExpect(status().isNotFound());

        // Linking: Ben cannot create or move his own todo onto Ann's goal.
        var body = new LinkedHashMap<String, Object>();
        body.put("title", "Sneaky");
        body.put("goalId", goalId);
        call(post("/api/engagement/todos"), BEN, body).andExpect(status().isNotFound());
        var bens = todo(BEN, "Ben todo", null, null);
        call(put("/api/engagement/todos/" + bens.get("id").asString()), BEN, todoUpdate(bens, false, goalId))
                .andExpect(status().isNotFound());
        // The database refuses a cross-owner link even if the service check were bypassed.
        assertThatThrownBy(() -> jdbc.update(
                        "UPDATE todo SET goal_id=? WHERE id=?",
                        UUID.fromString(goalId),
                        UUID.fromString(bens.get("id").asString())))
                .hasMessageContaining("todo_goal");

        // Ann's data is untouched; owner cannot be set from the body.
        var annGoal =
                read(call(get("/api/engagement/goals/" + goalId), ANN, null).andExpect(status().isOk()));
        assertThat(annGoal.get("progress").asInt()).isEqualTo(20);
        assertThat(annGoal.has("ownerUserId")).isFalse();
        var spoof = new LinkedHashMap<String, Object>();
        spoof.put("title", "Mine");
        spoof.put("ownerUserId", ANN);
        call(post("/api/engagement/goals"), BEN, spoof).andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("SELECT owner_user_id FROM goal WHERE title='Mine'", Long.class))
                .isEqualTo(BEN);

        // Unauthenticated requests are rejected.
        mvc.perform(get("/api/engagement/goals")).andExpect(status().isUnauthorized());
    }

    @Test
    void validationVersionsAndArchivedLinks() throws Exception {
        for (Object progress : new Object[] {-1, 101, 1000, "\"abc\"", 50.5}) {
            String body = "{\"title\":\"Bad\",\"progress\":" + progress + "}";
            call(post("/api/engagement/goals"), ANN, body).andExpect(status().isBadRequest());
        }
        call(post("/api/engagement/goals"), ANN, Map.of("title", " ")).andExpect(status().isBadRequest());
        call(post("/api/engagement/goals"), ANN, Map.of("title", "x".repeat(201)))
                .andExpect(status().isBadRequest());
        call(post("/api/engagement/goals"), ANN, Map.of("title", "Bad\u0007")).andExpect(status().isBadRequest());
        call(post("/api/engagement/goals"), ANN, Map.of("title", "Old", "targetDate", "1999-12-31"))
                .andExpect(status().isBadRequest());
        call(post("/api/engagement/todos"), ANN, Map.of("title", "Far", "dueDate", "2999-01-01"))
                .andExpect(status().isBadRequest());
        call(post("/api/engagement/todos"), ANN, Map.of("title", "Bad link", "goalId", "not-a-uuid"))
                .andExpect(status().isBadRequest());
        call(get("/api/engagement/goals?limit=101"), ANN, null).andExpect(status().isBadRequest());
        call(get("/api/engagement/goals?status=DONE"), ANN, null).andExpect(status().isBadRequest());
        call(get("/api/engagement/goals/not-a-uuid"), ANN, null).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM goal", Integer.class))
                .isZero();

        var goal = goal(ANN, "Versioned", null, 0);
        var id = goal.get("id").asString();
        call(put("/api/engagement/goals/" + id), ANN, goalUpdate(goal, 101, "ACTIVE"))
                .andExpect(status().isBadRequest());
        call(put("/api/engagement/goals/" + id), ANN, goalUpdate(goal, 30, "ACTIVE"))
                .andExpect(status().isOk());
        // The same (now stale) version conflicts instead of overwriting.
        call(put("/api/engagement/goals/" + id), ANN, goalUpdate(goal, 40, "ACTIVE"))
                .andExpect(status().isConflict());
        call(delete("/api/engagement/goals/" + id + "?version=0"), ANN, null).andExpect(status().isConflict());
        assertThat(read(call(get("/api/engagement/goals/" + id), ANN, null))
                        .get("progress")
                        .asInt())
                .isEqualTo(30);

        var todo = todo(ANN, "Versioned todo", null, null);
        call(put("/api/engagement/todos/" + todo.get("id").asString()), ANN, todoUpdate(todo, true, null))
                .andExpect(status().isOk());
        call(put("/api/engagement/todos/" + todo.get("id").asString()), ANN, todoUpdate(todo, false, null))
                .andExpect(status().isConflict());
        call(delete("/api/engagement/todos/" + todo.get("id").asString() + "?version=0"), ANN, null)
                .andExpect(status().isConflict());

        // Archived goals cannot gain new todos.
        var current = read(call(get("/api/engagement/goals/" + id), ANN, null));
        call(put("/api/engagement/goals/" + id), ANN, goalUpdate(current, 30, "ARCHIVED"))
                .andExpect(status().isOk());
        var body = new LinkedHashMap<String, Object>();
        body.put("title", "Late");
        body.put("goalId", id);
        call(post("/api/engagement/todos"), ANN, body).andExpect(status().isConflict());
    }

    private Map<String, Object> importBody(
            UUID importId, List<Map<String, Object>> goals, List<Map<String, Object>> todos) {
        return Map.of("importId", importId, "goals", goals, "todos", todos);
    }

    private static Map<String, Object> legacyGoal(String localId, String title, Object progress) {
        var goal = new LinkedHashMap<String, Object>();
        goal.put("localId", localId);
        goal.put("title", title);
        goal.put("progress", progress);
        return goal;
    }

    private static Map<String, Object> legacyTodo(String localId, String title, String goalLocalId, boolean done) {
        var todo = new LinkedHashMap<String, Object>();
        todo.put("localId", localId);
        todo.put("title", title);
        todo.put("goalLocalId", goalLocalId);
        todo.put("completed", done);
        return todo;
    }

    @Test
    void legacyImportRetriesNeverDuplicateAndStayPerUser() throws Exception {
        var importId = UUID.randomUUID();
        var goals = List.of(legacyGoal("g-1", "Imported goal", 40), legacyGoal("g-2", "Second goal", null));
        var todos =
                List.of(legacyTodo("t-1", "Imported todo", "g-1", false), legacyTodo("t-2", "Done todo", null, true));
        var first = read(call(post("/api/engagement/imports"), ANN, importBody(importId, goals, todos))
                .andExpect(status().isOk()));
        assertThat(first.get("created").asInt()).isEqualTo(4);
        assertThat(first.get("skipped").asInt()).isZero();

        // Exact retry (e.g. the response was lost) and a new import id with overlapping records.
        var retry = read(call(post("/api/engagement/imports"), ANN, importBody(importId, goals, todos))
                .andExpect(status().isOk()));
        assertThat(retry.get("created").asInt()).isZero();
        assertThat(retry.get("skipped").asInt()).isEqualTo(4);
        assertThat(retry.get("goals").get(0).get("id").asString())
                .isEqualTo(first.get("goals").get(0).get("id").asString());
        var extra = List.of(legacyTodo("t-1", "Imported todo", "g-1", false), legacyTodo("t-3", "New", "g-2", false));
        var second = read(call(post("/api/engagement/imports"), ANN, importBody(UUID.randomUUID(), List.of(), extra))
                .andExpect(status().isOk()));
        assertThat(second.get("created").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM goal WHERE owner_user_id=?", Integer.class, ANN))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM todo WHERE owner_user_id=?", Integer.class, ANN))
                .isEqualTo(3);
        // t-3 linked through the goal mapping from the earlier import.
        var t3 = read(call(
                get("/api/engagement/todos/"
                        + second.get("todos").get(1).get("id").asString()),
                ANN,
                null));
        assertThat(t3.get("goalTitle").asString()).isEqualTo("Second goal");

        // The same local ids from another user are that user's own records.
        var bens = read(call(post("/api/engagement/imports"), BEN, importBody(importId, goals, todos))
                .andExpect(status().isOk()));
        assertThat(bens.get("created").asInt()).isEqualTo(4);
        assertThat(bens.get("goals").get(0).get("id").asString())
                .isNotEqualTo(first.get("goals").get(0).get("id").asString());

        // A deleted imported goal is not resurrected by a retry; its todos come in unlinked.
        var g1 = first.get("goals").get(0).get("id").asString();
        var g1Now = read(call(get("/api/engagement/goals/" + g1), ANN, null));
        call(
                        delete("/api/engagement/goals/" + g1 + "?version="
                                + g1Now.get("version").asLong()),
                        ANN,
                        null)
                .andExpect(status().isNoContent());
        call(
                        post("/api/engagement/imports"),
                        ANN,
                        importBody(UUID.randomUUID(), goals, List.of(legacyTodo("t-9", "After delete", "g-1", false))))
                .andExpect(status().isOk());
        call(get("/api/engagement/goals/" + g1), ANN, null).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("SELECT goal_id FROM todo WHERE title='After delete'", UUID.class))
                .isNull();

        // Invalid records reject the whole request; nothing partial is written.
        int before = jdbc.queryForObject("SELECT count(*) FROM goal", Integer.class);
        call(
                        post("/api/engagement/imports"),
                        ANN,
                        importBody(
                                UUID.randomUUID(),
                                List.of(legacyGoal("ok", "Fine", 10), legacyGoal("bad", "Bad", 150)),
                                List.of()))
                .andExpect(status().isBadRequest());
        call(
                        post("/api/engagement/imports"),
                        ANN,
                        importBody(
                                UUID.randomUUID(),
                                List.of(legacyGoal("ok", "Fine", 10)),
                                List.of(legacyTodo("x", "X", "nope", false))))
                .andExpect(status().isBadRequest());
        call(
                        post("/api/engagement/imports"),
                        ANN,
                        importBody(
                                UUID.randomUUID(),
                                List.of(legacyGoal("d", "A", 1), legacyGoal("d", "B", 2)),
                                List.of()))
                .andExpect(status().isBadRequest());
        // Ben cannot link to Ann's goals by guessing her local ids: his "g-2" is his own goal.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM goal", Integer.class))
                .isEqualTo(before);
        assertThat(outboxTypes()).containsOnly("personal.imported");
        assertThat(outboxTypes()).hasSize(4);
    }
}
