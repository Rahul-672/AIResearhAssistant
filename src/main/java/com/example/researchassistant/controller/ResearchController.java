package com.example.researchassistant.controller;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.example.researchassistant.service.ResearchService;
import com.example.researchassistant.service.ResearchService.ProgressListener;
import com.example.researchassistant.service.ResearchService.ResearchPlan;
import com.example.researchassistant.service.ResearchService.ResearchResult;
import com.example.researchassistant.service.ResearchService.SubTopic;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@RestController
@Validated
@RequestMapping("/api/research")
public class ResearchController {

    private static final Logger log = LoggerFactory.getLogger(ResearchController.class);
    private static final long SSE_TIMEOUT_MS = 5 * 60 * 1000L;
    private static final int MAX_QUESTION_LENGTH = 500;

    private final ResearchService researchService;
    private final ExecutorService researchExecutor;

    public ResearchController(ResearchService researchService, ExecutorService researchExecutor) {
        this.researchService = researchService;
        this.researchExecutor = researchExecutor;
    }

    /** Blocking JSON endpoint (kept for curl/Postman use). */
    @PostMapping
    public ResponseEntity<ResearchResult> research(@RequestBody ResearchRequest request) {
        if (request.question() == null || request.question().isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        if (request.question().length() > MAX_QUESTION_LENGTH) {
            throw new IllegalArgumentException("Question too long (max " + MAX_QUESTION_LENGTH + " chars)");
        }
        String conversationId = request.conversationId() != null
                ? request.conversationId() : UUID.randomUUID().toString();
        return ResponseEntity.ok(
                researchService.research(request.question().trim(), conversationId));
    }

    /**
     * Streaming endpoint: emits SSE events for each pipeline phase and
     * streams the final report token-by-token.
     *
     * Events: phase, brief, plan, subFindings, reportToken, done, error
     */
    @GetMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestParam @NotBlank @Size(max = MAX_QUESTION_LENGTH) String question,
                             @RequestParam(required = false) @Size(max = 64) String conversationId) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        String convId = conversationId != null && !conversationId.isBlank()
                ? conversationId : UUID.randomUUID().toString();

        researchExecutor.submit(() -> {
            try {
                ResearchResult result = researchService.research(
                        question.trim(), convId, new ProgressListener() {
                    @Override public void onPhase(String phase) {
                        send(emitter, "phase", Map.of("phase", phase));
                    }
                    @Override public void onBrief(String brief) {
                        send(emitter, "brief", Map.of("brief", brief));
                    }
                    @Override public void onPlan(ResearchPlan plan) {
                        send(emitter, "plan", plan);
                    }
                    @Override public void onSubFindings(SubTopic subTopic, String findings) {
                        send(emitter, "subFindings",
                                Map.of("topic", subTopic.topic(), "findings", findings));
                    }
                    @Override public void onReportToken(String token) {
                        send(emitter, "reportToken", Map.of("token", token));
                    }
                });
                send(emitter, "done", Map.of("conversationId", convId,
                        "report", result.report()));
                emitter.complete();
            } catch (Exception e) {
                log.error("Research stream failed", e);
                send(emitter, "error", Map.of("message",
                        e.getMessage() != null ? e.getMessage() : "Research failed"));
                emitter.completeWithError(e);
            }
        });
        return emitter;
    }

    private void send(SseEmitter emitter, String event, Object data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            // Client disconnected mid-stream; nothing to do.
            log.debug("SSE client gone: {}", e.getMessage());
        }
    }

    public record ResearchRequest(String question, String conversationId) {}
}
