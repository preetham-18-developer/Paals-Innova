package com.smartnav.core.domain.sos;

import com.fasterxml.jackson.databind.JsonNode;
import com.smartnav.core.config.AppProperties;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.reactor.bulkhead.operator.BulkheadOperator;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Background SOS dispatcher executing on a dedicated bounded scheduler:
 *   1. Primary:  n8n webhook (sosN8nCB)
 *   2. Fallback: Twilio WhatsApp REST API (sosTwilioCB)
 *
 * Updates sos_events honestly (ACCEPTED_BY_N8N / ACCEPTED_BY_TWILIO / FAILED).
 */
@Service
public class SosDispatcherService {

    private static final Logger log = LoggerFactory.getLogger(SosDispatcherService.class);
    private static final DateTimeFormatter IST_FMT = DateTimeFormatter.ofPattern("dd MMM yyyy, hh:mm:ss a");

    private final WebClient n8nClient;
    private final WebClient twilioClient;
    private final SosEventRepository repository;
    private final AppProperties props;
    private final CircuitBreakerRegistry cbRegistry;
    private final BulkheadRegistry bhRegistry;

    public record DispatchTask(
            String eventId,
            String recipientName,
            String recipientPhoneE164,
            String triggerMethod,
            String triggerPhrase,
            String language,
            boolean testMode,
            String mapsUrl,
            Double latitude,
            Double longitude,
            Double accuracyMeters
    ) {}

    public SosDispatcherService(
            @Qualifier("sosN8nWebClient") WebClient n8nClient,
            @Qualifier("sosTwilioWebClient") WebClient twilioClient,
            SosEventRepository repository,
            AppProperties props,
            CircuitBreakerRegistry cbRegistry,
            BulkheadRegistry bhRegistry
    ) {
        this.n8nClient = n8nClient;
        this.twilioClient = twilioClient;
        this.repository = repository;
        this.props = props;
        this.cbRegistry = cbRegistry;
        this.bhRegistry = bhRegistry;
    }

    public void enqueueAsync(DispatchTask task) {
        dispatchNow(task)
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(
                        ignored -> {},
                        err -> log.error("Unexpected async SOS dispatch failure eventId={}", task.eventId(), err)
                );
    }

    public Mono<String> dispatchNow(DispatchTask task) {
        AppProperties.Sos sosCfg = props.sos();
        String n8nUrl = task.testMode() && sosCfg.n8nWebhookTestUrl() != null && !sosCfg.n8nWebhookTestUrl().isBlank()
                ? sosCfg.n8nWebhookTestUrl()
                : sosCfg.n8nWebhookUrl();

        if (n8nUrl != null && !n8nUrl.isBlank()) {
            return sendToN8n(n8nUrl, task)
                    .flatMap(msgId -> repository.updateDispatchOutcome(
                                    task.eventId(),
                                    task.testMode() ? "TEST_SIMULATED" : "ACCEPTED_BY_N8N",
                                    "n8n_webhook",
                                    false,
                                    msgId,
                                    "accepted",
                                    null,
                                    null,
                                    (short) 1)
                            .thenReturn("ACCEPTED_BY_N8N"))
                    .onErrorResume(n8nErr -> {
                        log.warn("n8n SOS dispatch failed eventId={}: {} — engaging Twilio fallback",
                                task.eventId(), n8nErr.getMessage());
                        if (!task.testMode() && sosCfg.isTwilioConfigured()) {
                            return sendToTwilioWithPersistence(task, true, (short) 2);
                        }
                        return persistFailure(task.eventId(), "n8n_webhook", false,
                                "N8N_FAILED", truncate(n8nErr.getMessage(), 450), (short) 1);
                    });
        }

        if (!task.testMode() && sosCfg.isTwilioConfigured()) {
            return sendToTwilioWithPersistence(task, false, (short) 1);
        }

        return persistFailure(task.eventId(), "none", false,
                "NO_PROVIDER_CONFIGURED", "Neither n8n webhook nor Twilio WhatsApp credentials are configured.", (short) 0);
    }

    private Mono<String> sendToN8n(String url, DispatchTask task) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("event_id", task.eventId());
        body.put("trigger_method", task.triggerMethod());
        body.put("trigger_phrase", task.triggerPhrase());
        body.put("language", task.language());
        body.put("test_mode", task.testMode());
        body.put("contact_name", task.recipientName());
        body.put("phone_number", task.recipientPhoneE164());
        body.put("maps_url", task.mapsUrl());
        if (task.latitude() != null && task.longitude() != null) {
            body.put("latitude", task.latitude());
            body.put("longitude", task.longitude());
            body.put("accuracy_meters", task.accuracyMeters());
        }

        return n8nClient.post()
                .uri(url)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .retrieve()
                .bodyToMono(JsonNode.class)
                .map(node -> node.hasNonNull("event_id") ? node.get("event_id").asText() : task.eventId())
                .defaultIfEmpty(task.eventId())
                .timeout(Duration.ofMillis(props.sos().n8nTimeoutMs()))
                .transformDeferred(BulkheadOperator.of(bhRegistry.bulkhead("sosN8nCB")))
                .transformDeferred(CircuitBreakerOperator.of(cbRegistry.circuitBreaker("sosN8nCB")));
    }

    private Mono<String> sendToTwilioWithPersistence(DispatchTask task, boolean fallbackAttempted, short attemptCount) {
        return sendToTwilio(task)
                .flatMap(sid -> repository.updateDispatchOutcome(
                                task.eventId(),
                                "ACCEPTED_BY_TWILIO",
                                "twilio_whatsapp",
                                fallbackAttempted,
                                sid,
                                "queued",
                                null,
                                null,
                                attemptCount)
                        .thenReturn("ACCEPTED_BY_TWILIO"))
                .onErrorResume(twErr -> {
                    log.error("Twilio SOS fallback failed eventId={}: {}", task.eventId(), twErr.getMessage());
                    return persistFailure(task.eventId(), "twilio_whatsapp", fallbackAttempted,
                            "TWILIO_FAILED", truncate(twErr.getMessage(), 450), attemptCount);
                });
    }

    private Mono<String> sendToTwilio(DispatchTask task) {
        AppProperties.Sos sosCfg = props.sos();
        String sid = sosCfg.twilioAccountSid();
        String token = sosCfg.twilioAuthToken();
        String from = sosCfg.twilioWhatsappNumber().startsWith("whatsapp:")
                ? sosCfg.twilioWhatsappNumber()
                : "whatsapp:" + sosCfg.twilioWhatsappNumber();
        String to = "whatsapp:" + task.recipientPhoneE164();

        String timeIst = ZonedDateTime.now(ZoneId.of("Asia/Kolkata")).format(IST_FMT);
        String locLine = task.mapsUrl() != null
                ? "Location: " + task.mapsUrl()
                : "Location: Not available or permission denied.";
        String message = "EMERGENCY SOS ALERT - Argus.AI\n"
                + "Contact: " + task.recipientName() + "\n"
                + "Time: " + timeIst + " (IST)\n"
                + locLine + "\n"
                + "Please reach out immediately or dial 112 if unreachable.";

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("To", to);
        form.add("From", from);
        form.add("Body", message);
        if (sosCfg.twilioStatusCallbackUrl() != null && !sosCfg.twilioStatusCallbackUrl().isBlank()) {
            form.add("StatusCallback", sosCfg.twilioStatusCallbackUrl());
        }

        String basicAuth = "Basic " + Base64.getEncoder()
                .encodeToString((sid + ":" + token).getBytes(StandardCharsets.UTF_8));

        return twilioClient.post()
                .uri("/2010-04-01/Accounts/{sid}/Messages.json", sid)
                .header("Authorization", basicAuth)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData(form))
                .retrieve()
                .bodyToMono(JsonNode.class)
                .map(node -> node.hasNonNull("sid") ? node.get("sid").asText() : "")
                .timeout(Duration.ofMillis(sosCfg.twilioTimeoutMs()))
                .transformDeferred(BulkheadOperator.of(bhRegistry.bulkhead("sosTwilioCB")))
                .transformDeferred(CircuitBreakerOperator.of(cbRegistry.circuitBreaker("sosTwilioCB")));
    }

    private Mono<String> persistFailure(
            String eventId, String channel, boolean fallback, String code, String detail, short attempts) {
        return repository.updateDispatchOutcome(
                        eventId, "FAILED", channel, fallback, null, "failed", code, detail, attempts)
                .thenReturn("FAILED");
    }

    private static String truncate(String s, int max) {
        if (s == null) return "Unknown error";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
