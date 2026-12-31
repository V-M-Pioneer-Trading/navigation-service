package de.vnm.navigation.support;

import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import de.vnm.navigation.config.MongoSettings;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;

import java.util.function.Consumer;

/**
 * The service's own MongoDB client, with a test looking at each command before it is sent, on the
 * thread that sends it. Import it and set {@link #onCommand}.
 */
@TestConfiguration(proxyBeanMethods = false)
public class CommandTap {

    public static volatile Consumer<CommandStartedEvent> onCommand = event -> {
    };

    @Bean
    @Primary
    MongoClient tappedMongoClient(Environment environment) {
        return MongoClients.create(MongoClientSettings.builder(
                        MongoSettings.from("", environment.getProperty("MONGODB_URI")))
                .addCommandListener(new CommandListener() {
                    @Override
                    public void commandStarted(CommandStartedEvent event) {
                        onCommand.accept(event);
                    }
                })
                .build());
    }
}
