package com.example.researchassistant.config;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Virtual-thread executor (Java 21) for running sub-researchers in parallel.
 * Each sub-researcher spends most of its time blocked on LLM/search HTTP
 * calls, which is exactly the workload virtual threads are designed for.
 */
@Configuration
public class ExecutorConfig {

    @Bean(destroyMethod = "close")
    public ExecutorService researchExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }
}
