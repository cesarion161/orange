package com.ai.orange.api;

import com.ai.orange.run.DeployHold;
import com.ai.orange.run.RunGate;
import com.ai.orange.run.SchedulerPause;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The coordinator's stop switch and its run counts. */
@RestController
@RequestMapping("/scheduler")
public class SchedulerController {

    private final SchedulerPause pause;
    private final DeployHold hold;
    private final SchedulerView view;

    public SchedulerController(SchedulerPause pause, DeployHold hold, SchedulerView view) {
        this.pause = pause;
        this.hold = hold;
        this.view = view;
    }

    /**
     * {@code {paused: {reason, until, since} | null, deploy_hold: {deploy_id, since, rollback_failed} | null,
     * runs: {<kind>: {queued, running, slots}}, max_concurrent}}
     */
    @GetMapping
    public Map<String, Object> status() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("paused", view.paused());
        body.put("deploy_hold", view.deployHold());
        body.put("runs", view.runs());
        body.put("max_concurrent", view.maxConcurrent());
        return body;
    }

    /** Pauses until resumed, or for {@code minutes}. The reason defaults to {@code operator}. */
    @PostMapping("/pause")
    public Map<String, Object> pause(@RequestBody(required = false) PauseRequest request) {
        String reason = request == null || request.reason() == null || request.reason().isBlank()
                ? "operator" : request.reason().strip();
        OffsetDateTime until = request == null || request.minutes() == null || request.minutes() <= 0
                ? null : OffsetDateTime.now().plusMinutes(request.minutes());
        pause.pause(reason, until);
        return status();
    }

    /**
     * Resumes the scheduler, and lifts a deploy hold whose rollback failed (only such a hold: a deploy that drains
     * or deploys keeps its own); the answer then says so ({@code deploy_hold_lifted}).
     */
    @PostMapping("/resume")
    public Map<String, Object> resume() {
        pause.resume();
        Optional<UUID> lifted = hold.liftFailed();
        Map<String, Object> body = status();
        lifted.ifPresent(id -> body.put("deploy_hold_lifted", RunGate.liftedWords(id)));
        return body;
    }

    public record PauseRequest(String reason, Integer minutes) {}
}
