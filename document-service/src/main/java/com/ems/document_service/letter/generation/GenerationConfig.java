package com.ems.document_service.letter.generation;

import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(GenerationProperties.class)
public class GenerationConfig {
    private static final Logger log = LoggerFactory.getLogger(GenerationConfig.class);

    /** The configured AI adapter, if any. Absent = only deterministic template drafts. */
    public static final class AiDrafting implements DisposableBean {
        private final AnthropicDraftGenerator generator;

        AiDrafting(AnthropicDraftGenerator generator) {
            this.generator = generator;
        }

        public Optional<AnthropicDraftGenerator> generator() {
            return Optional.ofNullable(generator);
        }

        @Override
        public void destroy() {
            if (generator != null) generator.destroy();
        }
    }

    @Bean
    AiDrafting aiDrafting(GenerationProperties props) {
        var ai = props.ai();
        if (!ai.enabled()) return new AiDrafting(null);
        if (!"anthropic".equals(ai.provider())) {
            log.warn("AI letter drafting is off: provider '{}' is not supported", ai.provider());
            return new AiDrafting(null);
        }
        if (!ai.usable()) {
            log.warn("AI letter drafting is off: no API key is configured");
            return new AiDrafting(null);
        }
        log.info("AI letter drafting is available: provider={}, model={}", ai.provider(), ai.model());
        return new AiDrafting(new AnthropicDraftGenerator(props));
    }
}
