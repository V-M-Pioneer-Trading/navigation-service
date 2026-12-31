package de.vnm.navigation.support;

import com.github.dockerjava.api.command.InspectContainerResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;

/**
 * The store every {@code @SpringBootTest} runs against: a MongoDB container the tests start
 * themselves. Both Mongo variables are always set here, so none is taken from the environment.
 */
public final class TestEnvironment {

    private static GenericContainer<?> mongo;

    private TestEnvironment() {
    }

    /** The suite's shared MongoDB container, and no SQLite file. */
    public static void store(DynamicPropertyRegistry registry) {
        store(registry, uri(sharedMongo()));
    }

    /** A given MongoDB address: a test's own container, or a port nothing answers on. */
    public static void store(DynamicPropertyRegistry registry, String mongoUri) {
        registry.add("MONGODB_SRV_HOST", () -> "");
        registry.add("MONGODB_URI", () -> mongoUri);
    }

    public static synchronized GenericContainer<?> sharedMongo() {
        if (mongo == null) {
            mongo = newMongo();
            mongo.start(); // Testcontainers removes it when the JVM ends.
        }
        return mongo;
    }

    public static GenericContainer<?> newMongo() {
        return new ReplicaSet();
    }

    public static String uri(GenericContainer<?> container) {
        // Direct: the member's own name is only known inside the container.
        return "mongodb://" + container.getHost() + ":" + container.getMappedPort(27017) + "/?directConnection=true";
    }

    /** A loopback port that was free a moment ago and has no listener. */
    public static String unreachableUri() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return "mongodb://127.0.0.1:" + socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A one-node replica set, as Atlas is one: the service writes in transactions. */
    private static final class ReplicaSet extends GenericContainer<ReplicaSet> {

        private ReplicaSet() {
            super("mongo:8.0");
            withExposedPorts(27017);
            withCommand("--replSet", "rs0");
        }

        @Override
        protected void containerIsStarted(InspectContainerResponse info) {
            try {
                ExecResult initiated = execInContainer("mongosh", "--quiet", "--eval",
                        "rs.initiate(); while (!db.hello().isWritablePrimary) sleep(100)");
                if (initiated.getExitCode() != 0) {
                    throw new IllegalStateException("rs.initiate failed: " + initiated.getStderr());
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
