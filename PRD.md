# PRD — Deep Research Assistant

| | |
|---|---|
| **Product** | Deep Research Assistant (Spring Boot) |
| **Version** | 1.0 |
| **Date** | 2026-07-18 |
| **Status** | Implemented |
| **Inspiration** | LangChain Academy — *Deep Research with LangGraph* course, rebuilt on the Java/Spring stack |

---

## 1. Overview

### 1.1 Problem
Answering a non-trivial question well ("Compare Kafka vs RabbitMQ for microservices") requires scoping the question, searching multiple sources, synthesizing evidence, and writing a structured answer with citations. Doing this manually takes hours; a single LLM call hallucinates and has stale knowledge.

### 1.2 Solution
A web application that runs a **multi-agent research pipeline**: it scopes the user's question into a research brief, decomposes it into sub-topics, researches each sub-topic **in parallel** with live web search, and streams a cited markdown report back to the browser in real time.

### 1.3 Goals
- Produce well-structured, source-cited research reports from a single question
- Support follow-up questions with conversation context
- Stream progress live (phases, sub-topic completion, report tokens)
- Run entirely on free tiers (Gemini + Tavily) — deployable as a zero-cost portfolio project
- Serve as a placements/interview portfolio piece demonstrating GenAI patterns on the Java stack

### 1.4 Non-goals
- Multi-user accounts / authentication (v1 is a demo; see §8 Future Work)
- Document upload / RAG over private files (future work)
- Horizontal scaling (in-process memory and rate-limit state; see §8)

---

## 2. Users

| User | Need |
|---|---|
| Primary: the developer (placements candidate) | A working, explainable GenAI project demonstrating agent patterns in Spring |
| Secondary: interviewers / recruiters | A live demo they can try; code they can read |
| Tertiary: anyone with the URL | Ask research questions, get cited reports |

---

## 3. Functional Requirements

| ID | Requirement | Status |
|---|---|---|
| FR-1 | User submits a research question via web UI or REST API | ✅ |
| FR-2 | System produces a research brief (scoping) before researching | ✅ |
| FR-3 | System decomposes the brief into 2–4 independent sub-topics | ✅ |
| FR-4 | Sub-topics are researched **in parallel**, each with live web search | ✅ |
| FR-5 | Final report is markdown with Summary / Key Findings / Conclusion / Sources | ✅ |
| FR-6 | Every factual claim traces to a searched source URL | ✅ (prompt-enforced) |
| FR-7 | Progress streams live: phase changes, brief, plan, per-sub-topic findings, report tokens | ✅ |
| FR-8 | Follow-up questions keep conversation context (per-conversation memory) | ✅ |
| FR-9 | Blocking JSON endpoint for programmatic use (curl/Postman) | ✅ |

## 4. Non-functional Requirements

| ID | Requirement | Implementation |
|---|---|---|
| NFR-1 | End-to-end research ≤ ~90s typical | Parallel sub-researchers (virtual threads); flash-tier model |
| NFR-2 | No secrets in code or git | Env vars only; `.env` git-ignored; `.env.example` documents keys |
| NFR-3 | Bounded cost per client | Per-IP rate limit (5 req/h default); question length cap (500 chars); sub-topics capped 2–4; tool calls capped per researcher |
| NFR-4 | Resilient to provider throttling (429) and hiccups (5xx) | Resilience4j retry ×3, exponential backoff + jitter; Reactor retry on stream start |
| NFR-5 | No internal details leak to clients | Global exception handler; prod profile strips messages/stack traces |
| NFR-6 | A hung dependency cannot stall a run | Tavily client: 10s connect / 30s read timeouts; search failures returned to the LLM as text (it adapts) |
| NFR-7 | Deployable to free-tier PaaS | Docker multi-stage; `PORT`-aware; health endpoints; non-root container |

---

## 5. Architecture

### 5.1 Pipeline

```
User question ──(conversation memory keyed by conversationId)
    │
    ▼
1. SCOPE    — LLM turns the question into a focused research brief
    │
    ▼
2. PLAN     — supervisor LLM decomposes brief into 2–4 sub-topics
    │          (structured output → Java records via .entity())
    ▼
3. RESEARCH — one sub-researcher agent per sub-topic, in PARALLEL on
    │          Java 21 virtual threads; each runs its own Tavily
    │          webSearch tool-calling loop (Spring AI drives the loop)
    ▼
4. REPORT   — findings merged; report streamed token-by-token (SSE)
```

This is the course's LangGraph supervisor architecture expressed as plain Java: LangGraph nodes → methods, edges → sequential calls, parallel fan-out → `CompletableFuture` on a virtual-thread executor, `interrupt()`-style progress → `ProgressListener` callbacks over SSE.

### 5.2 Tech stack

| Layer | Choice | Why |
|---|---|---|
| Framework | Spring Boot 3.5, Java 21 | Placements-relevant; virtual threads for parallel agents |
| AI | Spring AI 1.0 | First-class tool calling, structured output, memory, streaming |
| LLM | Gemini 2.5 Flash via OpenAI-compatible endpoint | Free tier; provider swap = one config change |
| Search | Tavily API | Free tier; built for LLM consumption |
| Concurrency | `CompletableFuture` + `newVirtualThreadPerTaskExecutor()` | Sub-researchers are I/O-bound — textbook virtual-thread workload |
| Memory | `MessageWindowChatMemory` (in-process, 20 msgs/conversation) | Simple; JDBC-swappable (§8) |
| Streaming | SSE (`SseEmitter` + Spring AI reactive `.stream()`) | One-directional server→client; simpler than WebSocket, proxy-friendly |
| Frontend | Single static HTML page, `marked.js`, `EventSource` | Served by Spring Boot — one deployable artifact |
| Rate limiting | Bucket4j token bucket, per-IP | Bounds spend; in-memory (Redis-swappable, §8) |
| Retry | Resilience4j | Absorbs free-tier 429s / transient 5xx |

### 5.3 Components

```
src/main/java/com/example/researchassistant/
├── ResearchAssistantApplication.java   # entry point
├── config/
│   ├── MemoryConfig.java               # ChatMemory bean (20-msg window per conversation)
│   ├── ExecutorConfig.java             # virtual-thread ExecutorService bean
│   ├── ResilienceConfig.java           # Resilience4j Retry bean (3 attempts, exp backoff)
│   └── RateLimitFilter.java            # Bucket4j per-IP filter on /api/**
├── controller/
│   ├── ResearchController.java         # POST /api/research + GET /api/research/stream
│   └── GlobalExceptionHandler.java     # clean JSON errors
├── service/ResearchService.java        # the 4-phase pipeline
└── tool/TavilySearchTool.java          # @Tool webSearch (timeouts, graceful failure)
```

### 5.4 API

**`GET /api/research/stream?question=...&conversationId=...`** (SSE)

| Event | Payload | When |
|---|---|---|
| `phase` | `{phase: scoping\|planning\|researching\|reporting}` | Each phase start |
| `brief` | `{brief}` | After scoping |
| `plan` | `{subTopics: [{topic, focus}]}` | After planning |
| `subFindings` | `{topic, findings}` | As each parallel researcher finishes |
| `reportToken` | `{token}` | Per streamed token |
| `done` | `{conversationId, report}` | Completion — pass `conversationId` back for follow-ups |
| `error` | `{message}` | On failure |

**`POST /api/research`** — body `{question, conversationId?}` → blocking JSON `{question, brief, plan, subResults, report}`.

**`GET /actuator/health`** (+ `/liveness`, `/readiness`) — probes.

Errors: `400` invalid input, `429` + `Retry-After` rate-limited, `500` sanitized.

---

## 6. Deployment

One artifact serves both frontend (static files) and backend.

### 6.1 Docker
Multi-stage build: Maven + JDK 21 → JRE 21 Alpine runtime. Non-root user, `MaxRAMPercentage=75` (respects container memory limits), honors injected `PORT`.

```bash
cp .env.example .env   # fill keys
docker compose up --build          # includes healthcheck on /actuator/health
```

### 6.2 Render (free tier) — recommended for the demo
1. Push repo to GitHub → Render **New Web Service** → runtime **Docker** (auto-detected)
2. Env vars: `GEMINI_API_KEY`, `TAVILY_API_KEY`, `SPRING_PROFILES_ACTIVE=prod`
3. Health check path `/actuator/health`
4. Caveat: free instances sleep → ~30s cold start on first request. Say so before demoing.

### 6.3 Railway
Deploy from GitHub repo; Dockerfile auto-detected; add the same env vars.

### 6.4 Config matrix

| Env var | Default | Purpose |
|---|---|---|
| `GEMINI_API_KEY` | — (required) | LLM auth |
| `TAVILY_API_KEY` | — (required) | Search auth |
| `PORT` | 8080 | Injected by PaaS |
| `SPRING_PROFILES_ACTIVE` | (none) | `prod` → quiet logs, sanitized errors, 5-min SSE timeout |
| `RATELIMIT_PER_HOUR` | 5 | Research requests per IP per hour |

---

## 7. Production measures already implemented

| Measure | Where | Detail |
|---|---|---|
| Rate limiting | `RateLimitFilter` | Bucket4j token bucket per IP; 429 + `Retry-After`; only meters `/api/**`; X-Forwarded-For-aware behind PaaS proxies |
| LLM retry | `ResilienceConfig` + `ResearchService.withRetry()` | 3 attempts, exponential backoff with jitter (1s→2s→4s); streaming phase retries only before first token (no duplicate text) |
| Timeouts | `TavilySearchTool` | 10s connect / 30s read; failure returned to LLM as text so the run adapts instead of dying |
| Error hygiene | `GlobalExceptionHandler`, `application-prod.yml` | Sanitized JSON; provider error bodies (which can echo prompts) never reach clients |
| Input validation | `ResearchController` | Question ≤500 chars (bounds token spend); bean validation on SSE params |
| Secrets | env vars, `.gitignore`, `.env.example` | Nothing sensitive in the repo |
| Container hardening | `Dockerfile` | Non-root, slim JRE, container-aware heap |
| Health probes | actuator | Docker healthcheck + PaaS health path + K8s-style liveness/readiness |
| Cost caps | prompts + validation | Sub-topics 2–4; tool calls 1–3 per researcher; question length cap; rate limit |

---

## 8. Future work — roadmap with how-to-apply

Ordered by value-for-effort. Each entry: what, why, and concretely how.

### 8.1 Authentication (highest priority before real public use)
**Why:** Anyone with the URL can burn LLM/search quota. Rate limiting slows abuse; auth stops it.
**How:**
1. Add `spring-boot-starter-security`.
2. Simplest useful scheme: static API key — a `OncePerRequestFilter` checking `X-API-Key` against a `${APP_API_KEY}` env var, applied to `/api/**`; permit static resources and `/actuator/health`.
3. For real users: OAuth2 login (`spring-boot-starter-oauth2-client`, Google provider ≈ 10 lines of yml) with per-user (not per-IP) rate-limit keys.

### 8.2 Distributed rate limiting
**Why:** Current buckets are per-instance in-memory: N replicas ⇒ N× the intended limit, and restarts reset buckets.
**How:**
1. Add `bucket4j-redis` + a managed Redis (Upstash free tier / Render Redis).
2. Replace the `ConcurrentHashMap` with a `LettuceBasedProxyManager` keyed by IP or user ID; bucket config stays identical.
3. Same Redis instance can then also back chat memory (8.3) and response caching (8.7).

### 8.3 Persistent conversation memory
**Why:** In-process memory dies on restart (Render free tier sleeps!) and can't be shared across replicas.
**How:**
1. Add `spring-ai-starter-model-chat-memory-repository-jdbc` + Postgres (Neon/Supabase free tier).
2. Replace `MessageWindowChatMemory`'s default in-memory repository with the JDBC `ChatMemoryRepository` bean — the `ChatMemory` interface stays the same, so `ResearchService` doesn't change.
3. Add a scheduled cleanup job deleting conversations older than 30 days.

### 8.4 Circuit breaker on top of retry
**Why:** Retry handles transient failures; when the provider is *down*, retrying every request adds latency and load. A breaker fails fast and recovers automatically.
**How:**
1. Already have `resilience4j-retry`; add `resilience4j-circuitbreaker`.
2. `CircuitBreakerRegistry` bean (e.g. 50% failure rate over 10 calls → open 30s, then half-open probes).
3. Compose: `CircuitBreaker.decorateSupplier(cb, Retry.decorateSupplier(retry, call))` inside the existing `withRetry()` — one-line change where calls are wrapped.
4. Surface open-circuit as a friendly 503 ("research provider unavailable, try again in a minute") in `GlobalExceptionHandler`.

### 8.5 Observability
**Why:** Token usage is money; per-phase latency is UX. You can't tune what you can't see.
**How:**
1. Spring AI already emits Micrometer metrics (`gen_ai.client.*`: token counts, durations, per model/call).
2. Add `micrometer-registry-prometheus`, expose `/actuator/prometheus`, scrape with Grafana Cloud free tier.
3. Dashboards: tokens/day (cost proxy), p95 per phase, retry + rate-limit counters (`resilience4j_retry_calls`).
4. For traces: `micrometer-tracing-bridge-otel` + OTLP exporter → the 4-phase pipeline appears as spans, parallel sub-researchers visibly fanned out. Screenshot it for the portfolio.

### 8.6 Hard cost enforcement
**Why:** Current caps are mostly prompt-level; a confused model could loop tool calls.
**How:**
1. Tool-call cap in code: a per-request `AtomicInteger` in `TavilySearchTool`; increment per call, return "search budget exhausted — write findings from evidence so far" beyond N. (Spring AI also supports internal `maxIterations` on the tool loop.)
2. Token ceiling per request: `maxTokens` on chat options in `application.yml`.
3. Daily global budget: a counter (Redis or DB) of tokens/day from Micrometer data; refuse new research (503 + friendly message) past the ceiling.
4. Provider-side billing alerts as the last line of defense.

### 8.7 Response caching
**Why:** Identical/similar questions re-run the whole pipeline (~60–90s, real quota).
**How:**
1. Exact-match first: Redis cache keyed by `hash(normalized question)`, TTL 24h — a `@Cacheable`-style check at the top of `research()`. Trivial and covers demo traffic (people try the placeholder question).
2. Semantic cache later: embed the question (Spring AI `EmbeddingModel`), cosine-match ≥0.95 against cached questions in a vector store.

### 8.8 RAG over uploaded documents
**Why:** "Research my PDFs" is the most-asked extension and the strongest interview add-on.
**How:**
1. Add `spring-ai-starter-vector-store-pgvector` (reuses the 8.3 Postgres) + a `POST /api/documents` upload endpoint.
2. Ingest: `TikaDocumentReader` (PDF/DOCX) → `TokenTextSplitter` → embed → store.
3. New `@Tool documentSearch(query)` exposed to sub-researchers alongside `webSearch` — the supervisor pattern needs no changes; researchers decide per query which source to use.

### 8.9 Evaluation harness
**Why:** Prompt changes silently regress quality; evals catch that.
**How:**
1. Golden set: ~20 questions + expected properties (sections present, ≥N distinct source URLs, no "as an AI" boilerplate).
2. Structural asserts in JUnit (cheap, deterministic); LLM-as-judge (Spring AI `FactCheckingEvaluator` / `RelevancyEvaluator`) for faithfulness of report to findings.
3. Run nightly in CI (free-tier friendly), not per-commit; track scores over time.

### 8.10 CI/CD
**Why:** Manual deploys drift; a pipeline is also placements-relevant.
**How:**
1. GitHub Actions: `mvn verify` + `docker build` on PR; on merge to `main`, trigger Render deploy via deploy hook URL (repo secret).
2. Add `spring-boot-starter-test` smoke test booting the context with dummy keys (`@SpringBootTest` + mocked ChatClient) so config regressions fail CI, not the demo.

---

## 9. Risks

| Risk | Impact | Mitigation |
|---|---|---|
| Free-tier quota exhaustion (Gemini 429s) | Demo fails | Retry+backoff (done); rate limit (done); circuit breaker (8.4); caching (8.7) |
| Render cold start (~30s) | Bad first impression | Warn in README/demo script; or a cron ping every 10 min |
| LLM hallucination despite citations | Wrong facts in report | Prompts require per-bullet URLs (done); eval harness (8.9); "verify sources" disclaimer in UI |
| Tavily outage | No evidence gathered | Timeouts + graceful tool failure (done) — model reports what it has; circuit breaker (8.4) |
| Memory loss on instance sleep | Follow-ups lose context | Documented; fix = JDBC memory (8.3) |
| Abuse of public endpoint | Quota burned | Rate limit (done); auth (8.1) before promoting the URL |

---

## 10. Success criteria

- [x] End-to-end research run produces a cited, structured markdown report
- [x] Sub-topics researched concurrently (log timestamps show overlap)
- [x] Live streaming: phases + tokens render in the browser as they happen
- [x] Follow-up question demonstrably uses prior context
- [x] `docker compose up` works from a fresh clone with only `.env` filled in
- [x] Clean build; no secrets in repo
- [ ] Deployed to a public URL (Render) — pending user's API keys/GitHub repo
- [ ] One future-work item (§8) implemented end-to-end as a stretch demo
