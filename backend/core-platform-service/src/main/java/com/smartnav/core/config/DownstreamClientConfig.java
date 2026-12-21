package com.smartnav.core.config;

import io.netty.channel.ChannelOption;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.time.Duration;

/**
 * Isolated persistent HTTP connection pools per downstream dependency so a stall
 * in one Python AI service can never starve SOS, Profile, or other AI routes.
 */
@Configuration
public class DownstreamClientConfig {

    private WebClient buildIsolatedClient(String name, String baseUrl, int maxConnections, long responseTimeoutMs, String internalToken) {
        ConnectionProvider provider = ConnectionProvider.builder(name + "-pool")
                .maxConnections(maxConnections)
                .pendingAcquireMaxCount(maxConnections * 2)
                .pendingAcquireTimeout(Duration.ofMillis(500))
                .maxIdleTime(Duration.ofSeconds(30))
                .maxLifeTime(Duration.ofMinutes(5))
                .build();

        HttpClient httpClient = HttpClient.create(provider)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 1500)
                .responseTimeout(Duration.ofMillis(responseTimeoutMs))
                .compress(true);

        WebClient.Builder builder = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .codecs(cfg -> cfg.defaultCodecs().maxInMemorySize(5 * 1024 * 1024));

        if (baseUrl != null && !baseUrl.isBlank()) {
            builder.baseUrl(baseUrl);
        }
        if (internalToken != null && !internalToken.isBlank()) {
            builder.defaultHeader("X-Internal-Service-Token", internalToken);
        }
        return builder.build();
    }

    @Bean
    @Qualifier("voiceIntentWebClient")
    public WebClient voiceIntentWebClient(AppProperties props) {
        return buildIsolatedClient(
                "voice-intent",
                props.downstream().voiceIntentUrl(),
                30,
                6500,
                props.internalServiceToken()
        );
    }

    @Bean
    @Qualifier("visionReasoningWebClient")
    public WebClient visionReasoningWebClient(AppProperties props) {
        return buildIsolatedClient(
                "vision-reasoning",
                props.downstream().visionReasoningUrl(),
                15,
                7500,
                props.internalServiceToken()
        );
    }

    @Bean
    @Qualifier("cvHazardWebClient")
    public WebClient cvHazardWebClient(AppProperties props) {
        return buildIsolatedClient(
                "cv-hazard",
                props.downstream().cvHazardUrl(),
                40,
                400,
                props.internalServiceToken()
        );
    }

    @Bean
    @Qualifier("healthProbeWebClient")
    public WebClient healthProbeWebClient(AppProperties props) {
        return buildIsolatedClient(
                "health-probe",
                "",
                12,
                Math.max(100, props.downstream().healthProbeTimeoutMs()),
                props.internalServiceToken()
        );
    }

    @Bean
    @Qualifier("sosN8nWebClient")
    public WebClient sosN8nWebClient(AppProperties props) {
        return buildIsolatedClient(
                "sos-n8n",
                "",
                20,
                props.sos().n8nTimeoutMs(),
                null
        );
    }

    @Bean
    @Qualifier("sosTwilioWebClient")
    public WebClient sosTwilioWebClient(AppProperties props) {
        return buildIsolatedClient(
                "sos-twilio",
                "https://api.twilio.com",
                20,
                props.sos().twilioTimeoutMs(),
                null
        );
    }
}
