package de.vnm.navigation.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/**
 * One tokenless {@code GET} of auth-service's public status, read for its {@code resetDate}
 * (meta#309): how this service learns that the game universe was reset. Never calls the game.
 * One request per call, fixed {@value #TIMEOUT_SECONDS} s budget for the whole exchange, no
 * retry (the caller polls again in a minute), no redirect.
 */
public class AuthStatusClient {

    static final long TIMEOUT_SECONDS = 2;
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;

    /** The status could not be read: transport failure, non-200, or an unreadable body. */
    public static class UnavailableException extends RuntimeException {
        public UnavailableException(String message) {
            super(message);
        }
    }

    private final URI endpoint;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS))
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(HttpClient.Builder.NO_PROXY)
            .build();

    public AuthStatusClient(URI endpoint, ObjectMapper mapper) {
        this.endpoint = endpoint;
        this.mapper = mapper;
    }

    /** The game's current reset date, or empty when auth-service has none to report. */
    public Optional<Instant> resetDate() {
        HttpResponse<java.io.InputStream> response;
        try {
            response = http.send(HttpRequest.newBuilder(endpoint)
                            .timeout(Duration.ofSeconds(TIMEOUT_SECONDS)).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            throw new UnavailableException("auth-service status not reachable: " + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UnavailableException("auth-service status read interrupted");
        }
        try (java.io.InputStream body = response.body()) {
            if (response.statusCode() != 200) {
                throw new UnavailableException("auth-service status answered " + response.statusCode());
            }
            byte[] bytes = body.readNBytes(MAX_RESPONSE_BYTES + 1);
            if (bytes.length > MAX_RESPONSE_BYTES) {
                throw new UnavailableException("auth-service status answer too large");
            }
            JsonNode status = mapper.readTree(bytes);
            String date = status.path("resetDate").asText("");
            return date.isBlank() ? Optional.empty() : Optional.of(parse(date));
        } catch (IOException e) {
            throw new UnavailableException("auth-service status unreadable: " + e.getClass().getSimpleName());
        }
    }

    /** An RFC 3339 instant, or a plain date read as midnight UTC. */
    static Instant parse(String date) {
        try {
            return OffsetDateTime.parse(date).toInstant();
        } catch (DateTimeParseException notAnInstant) {
            try {
                return LocalDate.parse(date).atStartOfDay().toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException neither) {
                throw new UnavailableException("auth-service status resetDate is not a date");
            }
        }
    }
}
