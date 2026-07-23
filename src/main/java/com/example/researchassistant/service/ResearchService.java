package com.example.researchassistant.service;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.stereotype.Service;

import com.example.researchassistant.tool.TavilySearchTool;

import io.github.resilience4j.retry.Retry;
import reactor.util.retry.RetrySpec;

/**
 * Deep-research pipeline, modeled on LangChain's "Deep Research with
 * LangGraph" course architecture — full multi-agent version:
 *
 *   1. SCOPE    - turn the question into a research brief
 *                 (with conversation memory, so follow-ups keep context)
 *   2. PLAN     - supervisor decomposes the brief into 2-4 sub-topics
 *                 (structured output)
 *   3. RESEARCH - one sub-researcher agent per sub-topic, running in
 *                 PARALLEL on virtual threads; each runs its own
 *                 webSearch tool-calling loop
 *   4. REPORT   - merge all findings and write the report, streamed
 *                 token-by-token to the caller
 */
@Service
public class ResearchService {

    private static final Logger log = LoggerFactory.getLogger(ResearchService.class);

    private static final String SCOPING_PROMPT = """
            You are a research scoping assistant. Transform the user's question
            into a clear, focused research brief.

            If earlier questions and briefs appear in the conversation, treat the
            new question as a follow-up and carry that context into the brief.

            The brief must contain:
            - The core research question, precisely restated
            - 3-5 specific sub-questions that must be answered
            - What a good answer looks like (scope boundaries)

            Keep it under 200 words. Output only the brief, no preamble.
            """;

    private static final String PLANNER_PROMPT = """
            You are a research supervisor. Decompose the research brief into
            2 to 3 independent sub-topics that can be researched in parallel.

            Each sub-topic needs:
            - topic: a short name
            - focus: one sentence describing exactly what to find out

            Sub-topics must not overlap and together must cover the whole brief.
            """;

    private static final String SUB_RESEARCHER_PROMPT = """
            You are a focused web researcher assigned ONE sub-topic of a larger
            research project.

            Use the webSearch tool to gather evidence. Follow these rules:
            - Make between 1 and 3 tool calls, each with a different focused query
            - Stay strictly within your assigned sub-topic
            - Prefer recent, authoritative sources

            Output your FINDINGS as a bullet list. Every bullet must state a
            fact and cite its source URL in parentheses. Output only the list.
            """;

    private static final String REPORT_PROMPT = """
            You are a report writer. Using the research brief and the findings
            gathered by several researchers below, write a well-structured
            markdown report.

            Structure:
            # <Title>
            ## Summary          (3-4 sentences)
            ## Key Findings     (organized sections with headers)
            ## Conclusion
            ## Sources          (numbered list of URLs cited)

            Base every claim on the findings. Do not invent facts.
            """;

    /** Progress callback so the SSE endpoint can stream the pipeline live. */
    public interface ProgressListener {
        default void onPhase(String phase) {}
        default void onBrief(String brief) {}
        default void onPlan(ResearchPlan plan) {}
        default void onSubFindings(SubTopic subTopic, String findings) {}
        default void onReportToken(String token) {}

        ProgressListener NOOP = new ProgressListener() {};
    }

    public record SubTopic(String topic, String focus) {}
    public record ResearchPlan(List<SubTopic> subTopics) {}
    public record SubResult(SubTopic subTopic, String findings) {}
    public record ResearchResult(String question, String brief, ResearchPlan plan,
                                 List<SubResult> subResults, String report) {}

    private final ChatClient chatClient;
    private final ChatMemory chatMemory;
    private final TavilySearchTool tavilySearchTool;
    private final ExecutorService researchExecutor;
    private final Retry llmRetry;
    private final int maxSubTopics;

    public ResearchService(ChatClient.Builder chatClientBuilder,
                           ChatMemory chatMemory,
                           TavilySearchTool tavilySearchTool,
                           ExecutorService researchExecutor,
                           Retry llmRetry,
                           @Value("${research.max-sub-topics:2}") int maxSubTopics) {
        this.chatClient = chatClientBuilder.build();
        this.chatMemory = chatMemory;
        this.tavilySearchTool = tavilySearchTool;
        this.researchExecutor = researchExecutor;
        this.llmRetry = llmRetry;
        this.maxSubTopics = maxSubTopics;
    }

    /** Runs a blocking LLM call under the retry policy (429s, transient 5xx). */
    private <T> T withRetry(String label, Supplier<T> call) {
        return Retry.decorateSupplier(llmRetry, () -> {
            try {
                return call.get();
            } catch (RuntimeException e) {
                log.warn("LLM call [{}] failed, may retry: {}", label, e.getMessage());
                throw e;
            }
        }).get();
    }

    public ResearchResult research(String question, String conversationId) {
        return research(question, conversationId, ProgressListener.NOOP);
    }

    public ResearchResult research(String question, String conversationId, ProgressListener listener) {
        // Phase 1: scoping, with conversation memory for follow-up questions
        listener.onPhase("scoping");
        log.info("Phase 1/4 - scoping [{}]: {}", conversationId, question);
        String brief = withRetry("scoping", () -> chatClient.prompt()
                .system(SCOPING_PROMPT)
                .user(question)
                .advisors(MessageChatMemoryAdvisor.builder(chatMemory).build())
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
                .call()
                .content());
        listener.onBrief(brief);

        // Phase 2: supervisor decomposes the brief into parallel sub-topics
        listener.onPhase("planning");
        log.info("Phase 2/4 - planning");
        ResearchPlan plan = withRetry("planning", () -> chatClient.prompt()
                .system(PLANNER_PROMPT)
                .user("Research brief:\n\n" + brief)
                .call()
                .entity(ResearchPlan.class));
        if (plan == null || plan.subTopics() == null || plan.subTopics().isEmpty()) {
            // Fallback: research the whole brief as a single topic
            plan = new ResearchPlan(List.of(new SubTopic("Main research", brief)));
        }
        // Hard cap enforced in code (not just the prompt): each sub-researcher
        // makes several LLM calls, and the parallel burst counts against
        // free-tier requests-per-minute quota.
        if (plan.subTopics().size() > maxSubTopics) {
            plan = new ResearchPlan(plan.subTopics().subList(0, maxSubTopics));
        }
        listener.onPlan(plan);

        // Phase 3: sub-researchers run in parallel on virtual threads
        listener.onPhase("researching");
        log.info("Phase 3/4 - {} sub-researchers in parallel", plan.subTopics().size());
        List<CompletableFuture<SubResult>> futures = plan.subTopics().stream()
                .map(st -> CompletableFuture.supplyAsync(() -> {
                    log.info("  sub-researcher [{}] started", st.topic());
                    String findings = withRetry("sub-researcher:" + st.topic(),
                            () -> chatClient.prompt()
                            .system(SUB_RESEARCHER_PROMPT)
                            .user("Overall research brief:\n\n%s\n\nYOUR sub-topic: %s\nFocus: %s"
                                    .formatted(brief, st.topic(), st.focus()))
                            .tools(tavilySearchTool)
                            .call()
                            .content());
                    log.info("  sub-researcher [{}] done", st.topic());
                    SubResult result = new SubResult(st, findings);
                    listener.onSubFindings(st, findings);
                    return result;
                }, researchExecutor))
                .toList();
        List<SubResult> subResults = futures.stream().map(CompletableFuture::join).toList();

        String mergedFindings = subResults.stream()
                .map(r -> "### Sub-topic: %s%n%s".formatted(r.subTopic().topic(), r.findings()))
                .collect(Collectors.joining("\n\n"));

        // Phase 4: report writing, streamed token-by-token.
        // Reactive path uses Reactor's retry (retries only if the stream fails
        // before the first token; mid-stream we'd emit duplicate text).
        listener.onPhase("reporting");
        log.info("Phase 4/4 - writing report (streaming)");
        StringBuilder reportBuilder = new StringBuilder();
        chatClient.prompt()
                .system(REPORT_PROMPT)
                .user("Research brief:\n\n%s\n\nFindings:\n\n%s".formatted(brief, mergedFindings))
                .stream()
                .content()
                .retryWhen(RetrySpec.backoff(2, java.time.Duration.ofSeconds(1))
                        .filter(t -> reportBuilder.isEmpty()))
                .doOnNext(token -> {
                    reportBuilder.append(token);
                    listener.onReportToken(token);
                })
                .blockLast();
        String report = reportBuilder.toString();

        return new ResearchResult(question, brief, plan, subResults, report);
    }
}
