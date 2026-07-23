# Research Assistant (Spring Boot + Spring AI)

A **deep-research assistant** inspired by LangChain's *Deep Research with LangGraph* course, rebuilt on the Java/Spring stack — including the full multi-agent supervisor pattern, conversation memory, and live SSE streaming.

## Architecture

Four-phase pipeline (mirrors the course's full multi-agent design):

```
User question ──(conversation memory: follow-ups keep context)
    │
    ▼
1. SCOPE    — LLM turns the question into a focused research brief
    │
    ▼
2. PLAN     — supervisor LLM decomposes the brief into 2–4 sub-topics
    │          (structured output → Java records)
    ▼
3. RESEARCH — one sub-researcher agent per sub-topic, running in
    │          PARALLEL on Java 21 virtual threads; each runs its own
    │          Tavily webSearch tool-calling loop
    ▼
4. REPORT   — findings merged; report written and STREAMED
               token-by-token to the browser over SSE
```

| Layer | Tech |
|---|---|
| Framework | Spring Boot 3.5, Spring AI 1.0, Java 21 |
| LLM | Groq Llama 3.3 70B by default (free tier ~14k req/day); any OpenAI-compatible provider (Gemini, OpenAI) swappable via `AI_BASE_URL`/`AI_MODEL`/`AI_API_KEY` |
| Web search | Tavily Search API (free tier) |
| Concurrency | `CompletableFuture` on a virtual-thread executor |
| Memory | Spring AI `MessageWindowChatMemory` (per-conversation, last 20 messages) |
| Streaming | Server-Sent Events (`SseEmitter` + Reactor `Flux` from Spring AI) |
| Rate limiting | Bucket4j per-IP token bucket (default 5 req/hour, `RATELIMIT_PER_HOUR`) |
| Resilience | Resilience4j retry ×3 with exponential backoff + jitter on LLM calls |
| UI | Single static page with live phase stepper + markdown rendering |

> 📄 Full product spec, deployment guide, and production roadmap: see **[PRD.md](PRD.md)**

## Setup

### 1. Get API keys (both free)

- **Groq** (LLM): https://console.groq.com/keys → create key (`gsk_...`)
- **Tavily** (search): https://app.tavily.com → sign up → copy API key

> Prefer Gemini/OpenAI? Set `AI_BASE_URL` + `AI_MODEL` too — see comments in `application.yml`. Note Gemini 2.5 Flash free tier is only ~20 requests/**day** (one research run ≈ 8-10 LLM calls), which is why Groq is the default.

### 2. Set environment variables

**Windows (PowerShell):**
```powershell
$env:AI_API_KEY="your-groq-key"
$env:TAVILY_API_KEY="your-tavily-key"
```

**macOS/Linux:**
```bash
export AI_API_KEY="your-groq-key"
export TAVILY_API_KEY="your-tavily-key"
```

### 3. Run

```bash
mvn spring-boot:run
```

Open http://localhost:8080, ask a question, watch the phases stream live. After the first answer the page enters follow-up mode — the next question keeps the conversation's context (e.g. "now compare their pricing").

## API

### Streaming (SSE)

```
GET /api/research/stream?question=...&conversationId=...   (conversationId optional)
```

Events: `phase`, `brief`, `plan`, `subFindings`, `reportToken`, `done`, `error`.
`done` carries the `conversationId` — pass it on the next request for follow-ups.

### Blocking JSON

```bash
curl -X POST http://localhost:8080/api/research \
  -H "Content-Type: application/json" \
  -d '{"question": "Compare Kafka vs RabbitMQ for microservices"}'
```

Response contains `brief`, `plan`, `subResults`, and the final `report` (markdown). Include `"conversationId"` to continue a conversation.

## Deployment

The frontend is static files served by Spring Boot, so **one artifact deploys both**.

### Docker (local or any host)

```bash
cp .env.example .env        # fill in your keys
docker compose up --build
```

Or without compose:

```bash
docker build -t research-assistant .
docker run -p 8080:8080 -e GEMINI_API_KEY=... -e TAVILY_API_KEY=... \
  -e SPRING_PROFILES_ACTIVE=prod research-assistant
```

The multi-stage Dockerfile builds with Maven, runs on a slim JRE 21 Alpine image as a **non-root user**, and respects the `PORT` env var that PaaS platforms inject.

### Render (free tier)

1. Push the repo to GitHub (`.gitignore` already excludes `.env`).
2. Render dashboard → **New → Web Service** → connect the repo.
3. Runtime: **Docker** (it auto-detects the Dockerfile).
4. Environment variables: `AI_API_KEY`, `TAVILY_API_KEY`, `SPRING_PROFILES_ACTIVE=prod`.
5. Health check path: `/actuator/health`.

Free instances sleep after inactivity — first request takes ~30s to cold-start. Fine for a placements demo; mention it before demoing.

### Railway

Same idea: **New Project → Deploy from GitHub repo**, add the two env vars, done. Railway auto-detects the Dockerfile and injects `PORT`.

### Health & probes

- `GET /actuator/health` — overall health (used by Docker healthcheck and PaaS)
- `GET /actuator/health/liveness`, `/actuator/health/readiness` — K8s-style probes

## Production-readiness notes

What's already handled, and what you'd add next (good interview material):

**Handled in this codebase**
- **Rate limiting** — `RateLimitFilter` (Bucket4j): per-IP token bucket on `/api/**`, 5 requests/hour by default (`RATELIMIT_PER_HOUR`), returns 429 + `Retry-After`. Bounds spend since every request costs LLM + search quota
- **Retry with backoff** — Resilience4j wraps every LLM call: 3 attempts, exponential backoff with jitter (1s→2s→4s), absorbing free-tier 429s and transient 5xx. The streamed report phase retries only before the first token so clients never see duplicate text
- **Secrets via env vars** — no keys in code or git; `.env` is git-ignored, `.env.example` documents what's needed
- **Error hygiene** — `GlobalExceptionHandler` + prod profile return clean JSON, never stack traces or provider error bodies (which can echo prompt contents)
- **HTTP timeouts** — Tavily client has connect/read timeouts; a hung search can't stall a research run. Search failures are returned to the LLM as text so it can retry differently instead of crashing the pipeline
- **Input validation** — question length capped (500 chars) to bound token spend per request; bean validation on the SSE endpoint
- **Container hardening** — non-root user, slim JRE image, `MaxRAMPercentage` so the JVM respects container memory limits
- **Health endpoints** — actuator health + liveness/readiness probes for orchestrators

**Next steps for real production (mention, don't necessarily build)**
- **Authentication** — Spring Security with API keys or OAuth; right now anyone who finds the URL can burn your quota (rate limiting slows this, auth stops it)
- **Distributed rate limiting** — current buckets are in-memory per instance; multiple replicas need `bucket4j-redis` so they share one bucket per client
- **Persistent memory** — `MessageWindowChatMemory` is in-process; conversations die on restart and don't share across replicas. Swap to Spring AI's JDBC-backed `ChatMemoryRepository` (Postgres) for horizontal scaling
- **Circuit breaker** — retry handles transient failures; add Resilience4j CircuitBreaker to fail fast when the provider is fully down
- **Observability** — Spring AI has built-in Micrometer instrumentation: token counts, latency per call, tool invocations. Wire to Prometheus/Grafana; add tracing to see the 4-phase pipeline as spans
- **Cost controls** — cap sub-topics (already 2–4), enforce tool-call caps in code (currently prompt-level), `maxTokens` ceilings, per-day budget alarms
- **CORS** — not needed now (same origin); if the frontend moves to a separate host (Vercel/Netlify), add a `CorsConfigurationSource` allowing that origin only

Each of these has a concrete implementation plan in **[PRD.md §8 — Future work](PRD.md)**.

## Project structure

```
src/main/java/com/example/researchassistant/
├── ResearchAssistantApplication.java   # Spring Boot entry point
├── config/
│   ├── MemoryConfig.java               # per-conversation chat memory bean
│   ├── ExecutorConfig.java             # virtual-thread executor bean
│   ├── ResilienceConfig.java           # Resilience4j retry policy for LLM calls
│   └── RateLimitFilter.java            # Bucket4j per-IP rate limiting on /api/**
├── controller/
│   ├── ResearchController.java         # POST /api/research + GET /api/research/stream (SSE)
│   └── GlobalExceptionHandler.java     # clean JSON errors, no leaked internals
├── service/ResearchService.java        # 4-phase pipeline (scope → plan → parallel research → report)
└── tool/TavilySearchTool.java          # @Tool web search via Tavily API
src/main/resources/
├── application.yml                     # Gemini + Tavily config, actuator health
├── application-prod.yml                # prod profile: quiet logs, no error details
└── static/index.html                   # live-streaming UI
Dockerfile                              # multi-stage build, non-root, PORT-aware
docker-compose.yml                      # local prod-like run with healthcheck
.env.example                            # documents required secrets
```

## Interview talking points

- **Tool calling / function calling**: `TavilySearchTool.webSearch` is annotated `@Tool`; Spring AI advertises it to the LLM, which decides when and how often to call it. Spring AI runs the multi-turn tool loop automatically.
- **Supervisor / multi-agent pattern**: the planner LLM call returns **structured output** bound straight to Java records (`.entity(ResearchPlan.class)`); each sub-topic becomes an independent sub-researcher agent — same architecture as the course's LangGraph supervisor, expressed as plain Java.
- **Virtual threads (Java 21)**: sub-researchers are I/O-bound (blocked on LLM + search HTTP calls), the textbook case for `Executors.newVirtualThreadPerTaskExecutor()` — thousands of cheap threads, no pool tuning.
- **Prompt chaining**: four LLM calls with distinct system prompts, each phase's output feeding the next — LangGraph nodes/edges as plain method calls.
- **Conversation memory**: `MessageChatMemoryAdvisor` injects prior turns into the scoping prompt keyed by `conversationId`, so "now compare their pricing" scopes correctly. Swappable to JDBC-backed memory for persistence.
- **SSE streaming**: the report is generated with Spring AI's reactive `.stream()` (`Flux<String>`) and forwarded token-by-token through an `SseEmitter`; intermediate phases stream as typed events, so the browser renders progress live.
- **Why an OpenAI-compatible endpoint**: Gemini exposes an OpenAI-compatible API, so the standard Spring AI OpenAI starter works with just a `base-url` override — swap to OpenAI/Groq with one config change.
- **Further extensions to mention**: RAG over uploaded PDFs with a vector store, JDBC-persisted memory, retry/rate-limit handling with Resilience4j, evaluation with LangSmith-style tracing (Spring AI observability + Micrometer).
