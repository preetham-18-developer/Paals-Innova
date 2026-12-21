package com.smartnav.core.domain.gateway;

import com.smartnav.core.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import org.springframework.web.reactive.socket.client.WebSocketClient;
import org.springframework.web.reactive.socket.server.support.WebSocketHandlerAdapter;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.Map;

/**
 * Public WebSocket reverse proxy:
 *   WS /ws/v2/cv/camera-quality?ticket=<tok>  ->  ws://cv-hazard-service:8003/ws/cv-check?ticket=<tok>
 *
 * Forwards binary JPEG frames (client -> cv-hazard-service) and JSON quality results
 * (cv-hazard-service -> client) so frontend/ communicates strictly with :8080.
 * Ticket validation (single-use GETDEL) runs inside cv-hazard-service.
 */
@Configuration
public class CvWebSocketProxyConfig {

    private static final Logger log = LoggerFactory.getLogger(CvWebSocketProxyConfig.class);

    @Bean
    public WebSocketHandlerAdapter webSocketHandlerAdapter() {
        return new WebSocketHandlerAdapter();
    }

    @Bean
    public HandlerMapping cvWebSocketHandlerMapping(AppProperties props) {
        WebSocketClient upstreamClient = new ReactorNettyWebSocketClient();
        String baseHttp = props.downstream().cvHazardUrl();
        String baseWs = toWsBaseUrl(baseHttp);

        WebSocketHandler handler = clientSession -> {
            String ticket = UriComponentsBuilder.fromUri(clientSession.getHandshakeInfo().getUri())
                    .build()
                    .getQueryParams()
                    .getFirst("ticket");

            if (ticket == null || ticket.isBlank()) {
                return clientSession.close(
                        new org.springframework.web.reactive.socket.CloseStatus(4401, "Missing WebSocket ticket"));
            }

            URI upstreamUri = UriComponentsBuilder.fromUriString(baseWs + "/ws/cv-check")
                    .queryParam("ticket", ticket.trim())
                    .build(true)
                    .toUri();

            return upstreamClient.execute(upstreamUri, upstreamSession -> {
                Mono<Void> clientToUpstream = upstreamSession.send(
                        clientSession.receive()
                                .map(msg -> copyMessage(upstreamSession, msg))
                );
                Mono<Void> upstreamToClient = clientSession.send(
                        upstreamSession.receive()
                                .map(msg -> copyMessage(clientSession, msg))
                );
                return Mono.zip(clientToUpstream, upstreamToClient).then();
            }).onErrorResume(err -> {
                log.warn("CV WebSocket proxy closed: {}", err.getMessage());
                return clientSession.close();
            });
        };

        SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping();
        mapping.setOrder(1);
        mapping.setUrlMap(Map.of("/ws/v2/cv/camera-quality", handler));
        return mapping;
    }

    private static WebSocketMessage copyMessage(WebSocketSession target, WebSocketMessage source) {
        byte[] bytes = new byte[source.getPayload().readableByteCount()];
        source.getPayload().read(bytes);
        DataBufferUtils.release(source.getPayload());
        return switch (source.getType()) {
            case BINARY -> target.binaryMessage(f -> f.wrap(bytes));
            case TEXT -> target.textMessage(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
            case PING -> target.pingMessage(f -> f.wrap(bytes));
            case PONG -> target.pongMessage(f -> f.wrap(bytes));
        };
    }

    static String toWsBaseUrl(String httpUrl) {
        String clean = (httpUrl == null || httpUrl.isBlank()) ? "http://localhost:8003" : httpUrl.trim();
        if (clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
        if (clean.startsWith("https://")) return "wss://" + clean.substring("https://".length());
        if (clean.startsWith("http://")) return "ws://" + clean.substring("http://".length());
        return clean;
    }
}
