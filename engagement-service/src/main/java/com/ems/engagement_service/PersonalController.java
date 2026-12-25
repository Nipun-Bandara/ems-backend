package com.ems.engagement_service;

import static com.ems.engagement_service.Personal.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.PositiveOrZero;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/** Self-scoped: the owner is always the authenticated gateway user, never a request field. */
@RestController
@Validated
@RequestMapping("/api/engagement")
public class PersonalController {
    private final PersonalService personal;
    private final LegacyImportService imports;

    public PersonalController(PersonalService personal, LegacyImportService imports) {
        this.personal = personal;
        this.imports = imports;
    }

    /** Idempotent per record: safe to retry until the browser sees this response. */
    @PostMapping("/imports")
    public LegacyImport.Result importLegacy(Authentication actor, @Valid @RequestBody LegacyImport.Request request) {
        return imports.importRecords(user(actor), request);
    }

    private static long user(Authentication actor) {
        return Long.parseLong(actor.getName());
    }

    @GetMapping("/goals")
    public GoalPage goals(
            Authentication actor,
            @RequestParam(required = false) List<GoalStatus> status,
            @RequestParam(defaultValue = "0") @Min(0) @Max(100000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        return personal.goals(user(actor), status, page, limit);
    }

    @GetMapping("/goals/{id}")
    public Goal goal(Authentication actor, @PathVariable UUID id) {
        return personal.goal(user(actor), id);
    }

    @PostMapping("/goals")
    public ResponseEntity<Goal> createGoal(Authentication actor, @Valid @RequestBody GoalInput input) {
        var goal = personal.createGoal(user(actor), input);
        return ResponseEntity.created(URI.create("/api/engagement/goals/" + goal.id()))
                .body(goal);
    }

    @PutMapping("/goals/{id}")
    public Goal updateGoal(Authentication actor, @PathVariable UUID id, @Valid @RequestBody GoalUpdate input) {
        return personal.updateGoal(user(actor), id, input);
    }

    @DeleteMapping("/goals/{id}")
    public ResponseEntity<Void> deleteGoal(
            Authentication actor, @PathVariable UUID id, @RequestParam @PositiveOrZero long version) {
        personal.deleteGoal(user(actor), id, version);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/todos")
    public TodoPage todos(
            Authentication actor,
            @RequestParam(defaultValue = "ALL") TodoFilter filter,
            @RequestParam(required = false) UUID goalId,
            @RequestParam(defaultValue = "0") @Min(0) @Max(100000) int page,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return personal.todos(user(actor), filter, goalId, page, limit);
    }

    @GetMapping("/todos/{id}")
    public Todo todo(Authentication actor, @PathVariable UUID id) {
        return personal.todo(user(actor), id);
    }

    @PostMapping("/todos")
    public ResponseEntity<Todo> createTodo(Authentication actor, @Valid @RequestBody TodoInput input) {
        var todo = personal.createTodo(user(actor), input);
        return ResponseEntity.created(URI.create("/api/engagement/todos/" + todo.id()))
                .body(todo);
    }

    @PutMapping("/todos/{id}")
    public Todo updateTodo(Authentication actor, @PathVariable UUID id, @Valid @RequestBody TodoUpdate input) {
        return personal.updateTodo(user(actor), id, input);
    }

    @DeleteMapping("/todos/{id}")
    public ResponseEntity<Void> deleteTodo(
            Authentication actor, @PathVariable UUID id, @RequestParam @PositiveOrZero long version) {
        personal.deleteTodo(user(actor), id, version);
        return ResponseEntity.noContent().build();
    }
}
