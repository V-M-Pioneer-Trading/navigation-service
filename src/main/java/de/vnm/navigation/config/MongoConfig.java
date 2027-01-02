package de.vnm.navigation.config;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * The client and the {@code navigation} database. Neither bean connects: the driver does that on
 * its own threads, so the service starts while the store is down.
 */
@Configuration
public class MongoConfig {

    static final String DATABASE = "navigation";

    @Bean
    public MongoClient mongoClient(Environment environment) {
        return MongoClients.create(MongoSettings.from(
                environment.getProperty("MONGODB_SRV_HOST"), environment.getProperty("MONGODB_URI")));
    }

    @Bean
    public MongoDatabase navigationDatabase(MongoClient client) {
        return client.getDatabase(DATABASE);
    }
}
