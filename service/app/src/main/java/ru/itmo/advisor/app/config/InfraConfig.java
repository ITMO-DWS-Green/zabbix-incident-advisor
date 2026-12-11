package ru.itmo.advisor.app.config;

import java.nio.file.Path;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import ru.itmo.advisor.app.storage.LlmAuditRepository;
import ru.itmo.advisor.domain.port.LlmClient;
import ru.itmo.advisor.llm.LlmClients;
import ru.itmo.advisor.zabbix.TokenProvider;
import ru.itmo.advisor.zabbix.ZabbixApi;

/** Инфраструктура: клиент Zabbix, LLM, часы. Бизнес-логике сюда лезть не нужно. */
@Configuration
public class InfraConfig {

    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler analysisCommentScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("analysis-comment-");
        return scheduler;
    }

    @Bean(defaultCandidate = false)
    ThreadPoolTaskExecutor valueStreamExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(16);
        executor.setThreadNamePrefix("value-stream-");
        return executor;
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    ZabbixApi zabbixApi(AdvisorProperties props) {
        var z = props.zabbix();
        TokenProvider tokens = z.token() != null && !z.token().isBlank()
                ? TokenProvider.fixed(z.token())
                : TokenProvider.file(Path.of(z.tokenFile() == null ? "/secrets/zabbix-api-token" : z.tokenFile()));
        return ZabbixApi.create(z.url(), tokens);
    }

    @Bean
    LlmClient llmClient(AdvisorProperties props, LlmAuditRepository audit) {
        var l = props.llm();
        return LlmClients.create(l.provider(), l.baseUrl(), l.apiKey(), l.model(), l.timeout(), audit::record);
    }
}
