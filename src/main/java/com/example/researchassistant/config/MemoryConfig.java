package com.example.researchassistant.config;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Conversation memory so follow-up questions ("now compare their pricing")
 * are scoped with the context of earlier questions in the same conversation.
 */
@Configuration
public class MemoryConfig {

    @Bean
    public ChatMemory chatMemory() {
        // Keeps the last 20 messages per conversationId, in memory.
        return MessageWindowChatMemory.builder()
                .maxMessages(20)
                .build();
    }
}
