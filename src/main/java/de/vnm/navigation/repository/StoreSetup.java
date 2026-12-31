package de.vnm.navigation.repository;

import com.mongodb.MongoCommandException;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Indexes;
import org.springframework.stereotype.Component;

import java.util.List;

/** The collections and indexes of the database; safe to run at every start. */
@Component
public class StoreSetup {

    private final MongoDatabase database;

    public StoreSetup(MongoDatabase database) {
        this.database = database;
    }

    /** Throws when the store could not be reached. */
    public void prepare() {
        for (String collection : List.of(Store.WAYPOINTS, Store.SHIPYARDS, Store.CONSTRUCTION_SITES, Store.SYSTEMS,
                Store.UNIVERSE_STATE)) {
            try {
                database.createCollection(collection);
            } catch (MongoCommandException e) {
                if (e.getErrorCode() != 48) {   // NamespaceExists
                    throw e;
                }
            }
        }
        for (String collection : List.of(Store.WAYPOINTS, Store.SHIPYARDS, Store.CONSTRUCTION_SITES)) {
            database.getCollection(collection).createIndex(Indexes.ascending("systemSymbol"));
        }
    }
}
