package de.vnm.navigation.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * One tokenless {@code GET} of auth-service's public status, read for its {@code resetDate}
 * (meta#309): how this service learns that the game universe was reset. Never calls the game.
 * One request per call, fixed {@value #TIMEOUT_SECONDS} s budget for the whole exchange, body
 * included (the request's own timeout ends with the headers), no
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
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        CompletableFuture<HttpResponse<Void>> exchange = http.sendAsync(
                HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(TIMEOUT_SECONDS)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArrayConsumer(chunk -> chunk.ifPresent(bytes -> {
                    // Thrown from here, it ends the exchange: nothing more is read.
                    if (body.size() + bytes.length > MAX_RESPONSE_BYTES) {
                        throw new UnavailableException("auth-service status answer too large");
                    }
                    body.writeBytes(bytes);
                })));
        try {
            int status = exchange.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).statusCode();
            if (status != 200) {
                throw new UnavailableException("auth-service status answered " + status);
            }
            String date = mapper.readTree(body.toByteArray()).path("resetDate").asText("");
            return date.isBlank() ? Optional.empty() : Optional.of(parse(date));
        } catch (TimeoutException e) {
            exchange.cancel(true);
            throw new UnavailableException("auth-service status not answered within " + TIMEOUT_SECONDS + " s");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof UnavailableException tooLarge) {
                throw tooLarge;
            }
            throw new UnavailableException("auth-service status not readable: " + e.getCause().getClass().getSimpleName());
        } catch (InterruptedException e) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            throw new UnavailableException("auth-service status read interrupted");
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
