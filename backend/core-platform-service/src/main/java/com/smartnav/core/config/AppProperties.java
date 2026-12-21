package com.smartnav.core.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties(prefix = "smartnav")
public record AppProperties(
        String internalServiceToken,
        Cors cors,
        Downstream downstream,
        Sos sos,
        Ws ws,
        Cache cache
) {
    public record Cors(String allowedOrigins) {}

    public record Downstream(
            String voiceIntentUrl,
            String visionReasoningUrl,
            String cvHazardUrl,
            long healthProbeTimeoutMs
    ) {}

    public record Sos(
            String n8nWebhookUrl,
            String n8nWebhookTestUrl,
            String twilioAccountSid,
            String twilioAuthToken,
            String twilioWhatsappNumber,
            String twilioStatusCallbackUrl,
            long cooldownSeconds,
            long idempotencyTtlSeconds,
            long n8nTimeoutMs,
            long twilioTimeoutMs,
            List<Long> retryBackoffMs
    ) {
        public boolean isN8nConfigured() {
            return n8nWebhookUrl != null && !n8nWebhookUrl.isBlank();
        }

        public boolean isTwilioConfigured() {
            return twilioAccountSid != null && !twilioAccountSid.isBlank()
                    && twilioAuthToken != null && !twilioAuthToken.isBlank();
        }
    }

    public record Ws(long ticketTtlSeconds) {}

    public record Cache(long profileTtlSeconds, long configTtlSeconds) {}
}
