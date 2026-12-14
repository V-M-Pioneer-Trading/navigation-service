package de.vnm.navigation.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.exception.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Before the fix {@link SpaceTradersClient} had no read timeout, so a gateway that
 * accepted the connection and never answered held the caller (and, behind
 * {@code SingleFlight}, every follower) until restart. A mock server cannot show that, since
 * it never times out; this test talks to a real socket that accepts and stays silent.
 */
class SpaceTradersClientReadTimeoutTest {

    @Test
    void readTimeout_floorIsTheGatewayRetryBound() {
        assertThat(SpaceTradersClient.READ_TIMEOUT)
                .as("st-gateway retries a 429 up to 5 times with up to 30 s of backoff each (150 s); "
                        + "a read timeout below that cuts a legitimate slow answer")
                .isGreaterThanOrEqualTo(Duration.ofSeconds(150));
    }

    @Test
    void silentGateway_endsAs504_andTheGameRequestIsNeverResent() throws Exception {
        AtomicInteger accepted = new AtomicInteger();
        List<Socket> held = new CopyOnWriteArrayList<>();
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread acceptor = new Thread(() -> {
                try {
                    while (true) {
                        held.add(silent.accept()); // accept, read nothing, write nothing
                        accepted.incrementAndGet();
                    }
                } catch (IOException closed) {
                    // the server socket was closed by the test
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();

            SpaceTradersClient client = new SpaceTradersClient(RestClient.builder(), new ObjectMapper(),
                    "http://127.0.0.1:" + silent.getLocalPort() + "/proxy", Duration.ofMillis(300));

            ApiException thrown = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                try {
                    client.fetchWaypoint("X1-FQ86", "X1-FQ86-B29", null);
                    return null;
                } catch (ApiException e) {
                    return e;
                }
            });

            assertThat(thrown).isNotNull();
            assertThat(thrown.getStatus()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
            assertThat(thrown.getMessage()).startsWith("st-gateway did not answer while fetching waypoint X1-FQ86-B29");

            // The gateway may still be working on the first request: a timeout must not
            // make this service send a second one. Give a hidden retry time to show up.
            Thread.sleep(500);
            assertThat(accepted.get()).as("connections the gateway accepted").isEqualTo(1);
        } finally {
            for (Socket s : new ArrayList<>(held)) {
                try { s.close(); } catch (IOException ignored) { }
            }
        }

    }
    @Test
    void gatewayThatStallsMidBody_endsAs504_withOneConnection() throws Exception {
        AtomicInteger accepted = new AtomicInteger();
        List<Socket> held = new CopyOnWriteArrayList<>();
        try (ServerSocket stalling = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread acceptor = new Thread(() -> {
                try {
                    while (true) {
                        Socket s = stalling.accept();
                        held.add(s);
                        accepted.incrementAndGet();
                        s.getInputStream().read(new byte[4096]); // the request
                        s.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                                + "Content-Length: 1000\r\n\r\n{\"data\":").getBytes(StandardCharsets.UTF_8));
                        s.getOutputStream().flush(); // headers and a few body bytes, then silence
                    }
                } catch (IOException closed) {
                    // the server socket was closed by the test
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();

            SpaceTradersClient client = new SpaceTradersClient(RestClient.builder(), new ObjectMapper(),
                    "http://127.0.0.1:" + stalling.getLocalPort() + "/proxy", Duration.ofMillis(300));

            ApiException thrown = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                try {
                    client.fetchWaypoint("X1-FQ86", "X1-FQ86-B29", null);
                    return null;
                } catch (ApiException e) {
                    return e;
                }
            });

            assertThat(thrown).isNotNull();
            assertThat(thrown.getStatus()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
            Thread.sleep(500);
            assertThat(accepted.get()).as("connections the gateway accepted").isEqualTo(1);
        } finally {
            for (Socket s : new ArrayList<>(held)) {
                try { s.close(); } catch (IOException ignored) { }
            }
        }
    }
}
