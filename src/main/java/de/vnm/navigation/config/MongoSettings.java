package de.vnm.navigation.config;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCredential;
import java.util.concurrent.TimeUnit;

/**
 * How the service reaches MongoDB, as market-service does. With an SRV host (production) it is
 * Atlas: TLS, and sign-in as the host's AWS role, so there is no password. Without one it is the
 * given URI (a container).
 *
 * <p>The SRV host is set on the builder rather than written into a {@code mongodb+srv://} string:
 * parsing such a string does a DNS TXT lookup on the calling thread and throws when DNS fails,
 * and the service must start then too.
 *
 * <p>The limits are constants, and they win over anything the URI says.
 */
public final class MongoSettings {

    static final String DEFAULT_URI = "mongodb://localhost:27017";

    private static final int SERVER_SELECTION_SECONDS = 2;
    private static final int CONNECT_SECONDS = 2;
    private static final int READ_SECONDS = 5;
    private static final int POOL_WAIT_SECONDS = 2;
    private static final int POOL_SIZE = 10;

    private MongoSettings() {
    }

    /** Both arguments may be null or blank; the SRV host wins. */
    public static MongoClientSettings from(String srvHost, String uri) {
        MongoClientSettings.Builder settings = MongoClientSettings.builder();
        if (srvHost == null || srvHost.isBlank()) {
            settings.applyConnectionString(new ConnectionString(uri == null || uri.isBlank() ? DEFAULT_URI : uri));
        } else {
            settings.applyToClusterSettings(cluster -> cluster.srvHost(srvHost.strip()))
                    .applyToSslSettings(tls -> tls.enabled(true))
                    .credential(MongoCredential.createAwsCredential(null, null));
        }
        return settings
                // A retry would double the time a hanging store holds a request thread.
                .retryReads(false)
                .applyToClusterSettings(cluster -> cluster.serverSelectionTimeout(SERVER_SELECTION_SECONDS, TimeUnit.SECONDS))
                .applyToSocketSettings(socket -> socket
                        .connectTimeout(CONNECT_SECONDS, TimeUnit.SECONDS)
                        .readTimeout(READ_SECONDS, TimeUnit.SECONDS))
                .applyToConnectionPoolSettings(pool -> pool
                        .maxWaitTime(POOL_WAIT_SECONDS, TimeUnit.SECONDS)
                        .maxSize(POOL_SIZE))
                .build();
    }
}
