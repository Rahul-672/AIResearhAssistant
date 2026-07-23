package com.example.researchassistant.tool;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Web search tool backed by the Tavily Search API (https://tavily.com).
 * Exposed to the LLM as a callable tool via Spring AI's @Tool annotation.
 */
@Component
public class TavilySearchTool {

    private static final Logger log = LoggerFactory.getLogger(TavilySearchTool.class);

    private final RestClient restClient;
    private final String apiKey;

    public TavilySearchTool(@Value("${tavily.api-key}") String apiKey) {
        this.apiKey = apiKey;
        // Explicit timeouts so a hung search API can't stall a whole research run
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(10));
        requestFactory.setReadTimeout(Duration.ofSeconds(30));
        this.restClient = RestClient.builder()
                .baseUrl("https://api.tavily.com")
                .requestFactory(requestFactory)
                .build();
    }

    @Tool(description = "Search the web for up-to-date information on a topic. "
            + "Returns titles, URLs and content snippets of the most relevant pages.")
    public String webSearch(
            @ToolParam(description = "The search query") String query) {

        log.debug("Tavily web search: {}", query);

        TavilyResponse response;
        try {
            response = restClient.post()
                    .uri("/search")
                    .header("Content-Type", "application/json")
                    .body(Map.of(
                            "api_key", apiKey,
                            "query", query,
                            "max_results", 5,
                            "include_answer", true))
                    .retrieve()
                    .body(TavilyResponse.class);
        } catch (RestClientException e) {
            // Return the failure to the LLM instead of crashing the run;
            // the model can retry with a different query or work with what it has.
            log.warn("Tavily search failed for '{}': {}", query, e.getMessage());
            return "Web search failed (" + e.getClass().getSimpleName()
                    + "). Try a different query or proceed with evidence you already have.";
        }

        if (response == null || response.results() == null || response.results().isEmpty()) {
            return "No search results found for: " + query;
        }

        String formatted = response.results().stream()
                .map(r -> "Title: %s%nURL: %s%nContent: %s".formatted(r.title(), r.url(), r.content()))
                .collect(Collectors.joining("\n\n---\n\n"));

        if (response.answer() != null && !response.answer().isBlank()) {
            formatted = "Summary answer: " + response.answer() + "\n\n---\n\n" + formatted;
        }
        return formatted;
    }

    record TavilyResponse(String answer, List<TavilyResult> results) {}

    record TavilyResult(String title, String url, String content) {}
}
