package de.vnm.navigation.repository;

import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.WriteModel;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * The {@code navigation} database, its transactions and the one write lock.
 *
 * <p><b>Writes.</b> Every write runs through {@link #write}: one at a time, each in a transaction.
 * One instance of the service runs, so a lock in it is enough, and a read inside a write (a
 * generation check, "is this site complete") cannot be overtaken by another write. Never call the
 * game inside it.
 *
 * <p><b>Reads</b> run beside writes. A read of more than one document that must be of one moment
 * runs through {@link #snapshot}.
 *
 * <p>Until {@link #open} (store reached, one-off copy done) every operation fails, so nothing is
 * written into a store that the copy still expects to find empty.
 */
@Component
public class Store {

    static final String WAYPOINTS = "waypoints";
    static final String SHIPYARDS = "shipyards";
    static final String CONSTRUCTION_SITES = "construction_sites";
    static final String SYSTEMS = "systems";
    static final String UNIVERSE_STATE = "universe_state";

    private static final TransactionOptions TRANSACTION = TransactionOptions.builder()
            .readConcern(ReadConcern.SNAPSHOT)
            .writeConcern(WriteConcern.MAJORITY)
            .build();

    private static final long TURN_WAIT_SECONDS = 2;

    private final MongoClient client;
    private final MongoDatabase database;
    private final ReentrantLock writes = new ReentrantLock();
    private final ThreadLocal<ClientSession> current = new ThreadLocal<>();
    private volatile boolean ready;

    public Store(MongoClient client, MongoDatabase database) {
        this.client = client;
        this.database = database;
    }

    public boolean ready() {
        return ready;
    }

    public void open() {
        ready = true;
    }

    public void requireReady() {
        if (!ready) {
            throw new MongoException("the store is not ready yet");
        }
    }

    /** Runs {@code work} alone among writes, in one transaction; a nested call joins it. */
    public <T> T write(Supplier<T> work) {
        requireReady();
        if (current.get() != null) {
            return work.get();
        }
        awaitTurn();
        try {
            return transaction(work);
        } finally {
            writes.unlock();
        }
    }

    /**
     * A write waits only so long for the one before it: with the store away each takes its
     * timeouts, and a queue would add them up.
     */
    private void awaitTurn() {
        try {
            if (!writes.tryLock(TURN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new MongoException("timed out waiting for the writes before this one");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MongoException("interrupted while waiting to write");
        }
    }

    public void write(Runnable work) {
        write(() -> {
            work.run();
            return null;
        });
    }

    /** Runs the reads of {@code work} against one state of the database; a nested call joins it. */
    <T> T snapshot(Supplier<T> work) {
        requireReady();
        return current.get() != null ? work.get() : transaction(work);
    }

    /** No retry: a request fails within the store's timeouts instead. */
    private <T> T transaction(Supplier<T> work) {
        try (ClientSession session = client.startSession()) {
            session.startTransaction(TRANSACTION);
            current.set(session);
            try {
                T result = work.get();
                session.commitTransaction();
                return result;
            } finally {
                current.remove();
                if (session.hasActiveTransaction()) {
                    session.abortTransaction();
                }
            }
        }
    }

    List<Document> find(String collection, Bson filter, Bson sort, Bson projection) {
        requireReady();
        ClientSession session = current.get();
        MongoCollection<Document> documents = database.getCollection(collection);
        FindIterable<Document> found = session == null ? documents.find(filter) : documents.find(session, filter);
        return found.sort(sort).projection(projection).into(new ArrayList<>());
    }

    List<Document> find(String collection, Bson filter) {
        return find(collection, filter, null, null);
    }

    Document findOne(String collection, Bson filter) {
        List<Document> found = find(collection, filter);
        return found.isEmpty() ? null : found.get(0);
    }

    void replace(String collection, Document document) {
        write(() -> {
            database.getCollection(collection).replaceOne(current.get(),
                    new Document("_id", document.get("_id")), document, new ReplaceOptions().upsert(true));
        });
    }

    void upsert(String collection, String id, Bson update) {
        write(() -> {
            database.getCollection(collection).updateOne(current.get(),
                    new Document("_id", id), update, new UpdateOptions().upsert(true));
        });
    }

    /** Several writes to one collection in one round trip. */
    void bulk(String collection, List<? extends WriteModel<Document>> models) {
        if (!models.isEmpty()) {
            write(() -> {
                database.getCollection(collection).bulkWrite(current.get(), models);
            });
        }
    }

    long delete(String collection, Bson filter) {
        return write(() -> database.getCollection(collection).deleteMany(current.get(), filter).getDeletedCount());
    }
}
