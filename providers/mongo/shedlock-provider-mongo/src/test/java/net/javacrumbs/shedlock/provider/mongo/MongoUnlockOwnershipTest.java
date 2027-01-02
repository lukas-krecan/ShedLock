/**
 * Copyright 2009 the original author or authors.
 *
 * <p>Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 * <p>http://www.apache.org/licenses/LICENSE-2.0
 *
 * <p>Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either
 * express or implied. See the License for the specific language governing permissions and
 * limitations under the License.
 */
package net.javacrumbs.shedlock.provider.mongo;

import static java.time.Duration.ZERO;
import static java.time.Duration.ofMinutes;
import static net.javacrumbs.shedlock.core.ClockProvider.now;
import static net.javacrumbs.shedlock.provider.mongo.MongoLockProvider.ID;
import static net.javacrumbs.shedlock.provider.mongo.MongoLockProvider.LOCKED_BY;
import static net.javacrumbs.shedlock.provider.mongo.MongoLockProvider.LOCK_UNTIL;
import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCommandException;
import com.mongodb.ServerAddress;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import net.javacrumbs.shedlock.core.ExtensibleLockProvider;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.SimpleLock;
import net.javacrumbs.shedlock.support.StorageBasedLockProvider;
import org.bson.BsonArray;
import org.bson.BsonDateTime;
import org.bson.BsonDocument;
import org.bson.BsonValue;
import org.bson.Document;
import org.bson.codecs.configuration.CodecRegistry;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.Test;

class MongoUnlockOwnershipTest {
    private static final String LOCK_NAME = "job";
    private static final CodecRegistry CODEC_REGISTRY = MongoClientSettings.getDefaultCodecRegistry();

    @Test
    void applicationTimeLateUnlockCannotReleaseAnotherHostsLock() {
        InMemoryLockCollection store = new InMemoryLockCollection(now());
        MongoCollection<Document> collection = store.asMongoCollection();

        ExtensibleLockProvider hostA = new MongoLockProvider(collection, "host-a");
        ExtensibleLockProvider hostB = new MongoLockProvider(collection, "host-b");
        ExtensibleLockProvider hostC = new MongoLockProvider(collection, "host-c");

        LockConfiguration expired = new LockConfiguration(now().minus(ofMinutes(20)), LOCK_NAME, ofMinutes(10), ZERO);
        LockConfiguration live = new LockConfiguration(now(), LOCK_NAME, ofMinutes(10), ZERO);

        Optional<SimpleLock> lockA = hostA.lock(expired);
        assertThat(lockA).isNotEmpty();

        Optional<SimpleLock> lockB = hostB.lock(live);
        assertThat(lockB).isNotEmpty();
        Document acquiredByB = store.get(LOCK_NAME);
        assertThat(acquiredByB.getString(LOCKED_BY)).isEqualTo("host-b");
        assertThat(acquiredByB.getDate(LOCK_UNTIL)).isEqualTo(Date.from(live.getLockAtMostUntil()));

        lockA.get().unlock();

        Document afterStaleUnlock = store.get(LOCK_NAME);
        assertThat(afterStaleUnlock.getString(LOCKED_BY)).isEqualTo("host-b");
        assertThat(afterStaleUnlock.getDate(LOCK_UNTIL)).isEqualTo(Date.from(live.getLockAtMostUntil()));
        assertThat(hostC.lock(live)).isEmpty();

        lockB.get().unlock();
        Optional<SimpleLock> lockC = hostC.lock(live);
        assertThat(lockC).isNotEmpty();
        assertThat(store.get(LOCK_NAME).getString(LOCKED_BY)).isEqualTo("host-c");
    }

    @Test
    void dbTimeLateUnlockCannotReleaseAnotherHostsLock() {
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");
        InMemoryLockCollection store = new InMemoryLockCollection(t0);
        MongoCollection<Document> collection = store.asMongoCollection();

        ExtensibleLockProvider hostA =
                new StorageBasedLockProvider(new DbTimeMongoStorageAccessor(collection, "host-a")) {};
        ExtensibleLockProvider hostB =
                new StorageBasedLockProvider(new DbTimeMongoStorageAccessor(collection, "host-b")) {};
        ExtensibleLockProvider hostC =
                new StorageBasedLockProvider(new DbTimeMongoStorageAccessor(collection, "host-c")) {};

        LockConfiguration config = new LockConfiguration(t0, LOCK_NAME, ofMinutes(10), ZERO);

        Optional<SimpleLock> lockA = hostA.lock(config);
        assertThat(lockA).isNotEmpty();
        assertThat(store.get(LOCK_NAME).getString(LOCKED_BY)).isEqualTo("host-a");

        // Advance server clock past A's lockAtMostFor
        Instant t1 = t0.plus(ofMinutes(20));
        store.setDbNow(t1);

        Optional<SimpleLock> lockB = hostB.lock(config);
        assertThat(lockB).isNotEmpty();
        Document acquiredByB = store.get(LOCK_NAME);
        assertThat(acquiredByB.getString(LOCKED_BY)).isEqualTo("host-b");
        assertThat(acquiredByB.getDate(LOCK_UNTIL)).isEqualTo(Date.from(t1.plus(ofMinutes(10))));

        lockA.get().unlock();

        Document afterStaleUnlock = store.get(LOCK_NAME);
        assertThat(afterStaleUnlock.getString(LOCKED_BY)).isEqualTo("host-b");
        assertThat(afterStaleUnlock.getDate(LOCK_UNTIL)).isEqualTo(Date.from(t1.plus(ofMinutes(10))));
        assertThat(hostC.lock(config)).isEmpty();

        lockB.get().unlock();
        assertThat(store.get(LOCK_NAME).getDate(LOCK_UNTIL)).isEqualTo(Date.from(t1));

        Optional<SimpleLock> lockC = hostC.lock(config);
        assertThat(lockC).isNotEmpty();
        assertThat(store.get(LOCK_NAME).getString(LOCKED_BY)).isEqualTo("host-c");
    }

    /** Minimal in-memory MongoCollection stub supporting the findOneAndUpdate filters and updates used by ShedLock. */
    private static final class InMemoryLockCollection {
        private final Map<String, Document> documents = new ConcurrentHashMap<>();
        private Instant dbNow;

        private InMemoryLockCollection(Instant dbNow) {
            this.dbNow = dbNow;
        }

        void setDbNow(Instant dbNow) {
            this.dbNow = dbNow;
        }

        Document get(String id) {
            Document doc = documents.get(id);
            return doc == null ? null : new Document(doc);
        }

        @SuppressWarnings("unchecked")
        MongoCollection<Document> asMongoCollection() {
            return (MongoCollection<Document>) Proxy.newProxyInstance(
                    MongoCollection.class.getClassLoader(),
                    new Class<?>[] {MongoCollection.class},
                    (proxy, method, args) -> {
                        if ("findOneAndUpdate".equals(method.getName())) {
                            Bson filter = (Bson) args[0];
                            Object update = args[1];
                            boolean upsert = args.length == 3
                                    && args[2] instanceof FindOneAndUpdateOptions opts
                                    && opts.isUpsert();
                            return handleFindOneAndUpdate(filter, update, upsert);
                        }
                        throw new UnsupportedOperationException("Unexpected call: " + method.getName());
                    });
        }

        private Document handleFindOneAndUpdate(Bson filter, Object update, boolean upsert) {
            BsonDocument filterDoc = filter.toBsonDocument(BsonDocument.class, CODEC_REGISTRY);
            String id = extractId(filterDoc);
            Document existing = documents.get(id);

            if (existing != null && matches(existing, filterDoc)) {
                Document updated = applyUpdate(new Document(existing), update);
                documents.put(id, updated);
                return existing;
            }
            if (upsert) {
                if (existing != null) {
                    throw new MongoCommandException(
                            BsonDocument.parse("{ \"code\": 11000, \"errmsg\": \"E11000 duplicate key error\" }"),
                            new ServerAddress());
                }
                Document inserted = applyUpdate(new Document(ID, id), update);
                documents.put(id, inserted);
                return null;
            }
            return null;
        }

        private String extractId(BsonDocument filter) {
            if (filter.containsKey(ID)) {
                return filter.getString(ID).getValue();
            }
            if (filter.containsKey("$and")) {
                for (BsonValue item : filter.getArray("$and")) {
                    String id = extractId(item.asDocument());
                    if (id != null) {
                        return id;
                    }
                }
            }
            return null;
        }

        private boolean matches(Document doc, BsonDocument filter) {
            for (Map.Entry<String, BsonValue> entry : filter.entrySet()) {
                String key = entry.getKey();
                BsonValue value = entry.getValue();
                if ("$and".equals(key)) {
                    for (BsonValue cond : value.asArray()) {
                        if (!matches(doc, cond.asDocument())) {
                            return false;
                        }
                    }
                } else if ("$expr".equals(key)) {
                    if (!matchesExpr(doc, value.asDocument())) {
                        return false;
                    }
                } else if (value.isDocument()) {
                    BsonDocument opDoc = value.asDocument();
                    if (opDoc.containsKey("$lte")) {
                        Instant fieldVal = ((Date) doc.get(key)).toInstant();
                        Instant bound =
                                Instant.ofEpochMilli(opDoc.getDateTime("$lte").getValue());
                        if (fieldVal.isAfter(bound)) {
                            return false;
                        }
                    } else if (opDoc.containsKey("$gt")) {
                        Instant fieldVal = ((Date) doc.get(key)).toInstant();
                        Instant bound =
                                Instant.ofEpochMilli(opDoc.getDateTime("$gt").getValue());
                        if (!fieldVal.isAfter(bound)) {
                            return false;
                        }
                    } else if (opDoc.containsKey("$exists")) {
                        boolean expected = opDoc.getBoolean("$exists").getValue();
                        if (doc.containsKey(key) != expected) {
                            return false;
                        }
                    } else {
                        throw new UnsupportedOperationException("Unsupported operator: " + opDoc);
                    }
                } else if (value.isString()) {
                    if (!value.asString().getValue().equals(doc.get(key))) {
                        return false;
                    }
                } else {
                    throw new UnsupportedOperationException("Unsupported filter value: " + entry);
                }
            }
            return true;
        }

        private boolean matchesExpr(Document doc, BsonDocument expr) {
            if (expr.containsKey("$lte")) {
                BsonArray args = expr.getArray("$lte");
                Instant left = evalInstant(doc, args.get(0));
                Instant right = evalInstant(doc, args.get(1));
                return !left.isAfter(right);
            }
            if (expr.containsKey("$gt")) {
                BsonArray args = expr.getArray("$gt");
                Instant left = evalInstant(doc, args.get(0));
                Instant right = evalInstant(doc, args.get(1));
                return left.isAfter(right);
            }
            throw new UnsupportedOperationException("Unsupported $expr: " + expr);
        }

        @SuppressWarnings("unchecked")
        private Document applyUpdate(Document target, Object update) {
            if (update instanceof List<?> pipeline) {
                for (Bson stage : (List<? extends Bson>) pipeline) {
                    applySetStage(target, stage.toBsonDocument(BsonDocument.class, CODEC_REGISTRY));
                }
            } else if (update instanceof Bson bsonUpdate) {
                applySetStage(target, bsonUpdate.toBsonDocument(BsonDocument.class, CODEC_REGISTRY));
            }
            return target;
        }

        private void applySetStage(Document target, BsonDocument stage) {
            BsonDocument setDoc = stage.getDocument("$set");
            for (Map.Entry<String, BsonValue> entry : setDoc.entrySet()) {
                target.put(entry.getKey(), evalValue(target, entry.getValue()));
            }
        }

        private Object evalValue(Document doc, BsonValue value) {
            if (value instanceof BsonDateTime dt) {
                return new Date(dt.getValue());
            }
            if (value.isString()) {
                String str = value.asString().getValue();
                if ("$$NOW".equals(str)) {
                    return Date.from(dbNow);
                }
                return str;
            }
            if (value.isDocument()) {
                BsonDocument expr = value.asDocument();
                if (expr.containsKey("$literal")) {
                    return expr.getString("$literal").getValue();
                }
                if (expr.containsKey("$add")) {
                    BsonArray args = expr.getArray("$add");
                    Instant base = evalInstant(doc, args.get(0));
                    long millis = args.get(1).asNumber().longValue();
                    return Date.from(base.plusMillis(millis));
                }
                if (expr.containsKey("$max")) {
                    BsonArray args = expr.getArray("$max");
                    Instant first = evalInstant(doc, args.get(0));
                    Instant second = evalInstant(doc, args.get(1));
                    return Date.from(first.isAfter(second) ? first : second);
                }
            }
            throw new UnsupportedOperationException("Unsupported update expression: " + value);
        }

        private Instant evalInstant(Document doc, BsonValue value) {
            if (value.isString()) {
                String str = value.asString().getValue();
                if ("$$NOW".equals(str)) {
                    return dbNow;
                }
                if (str.startsWith("$")) {
                    return ((Date) doc.get(str.substring(1))).toInstant();
                }
            }
            if (value.isDocument()) {
                return ((Date) evalValue(doc, value)).toInstant();
            }
            throw new UnsupportedOperationException("Unsupported instant expression: " + value);
        }
    }
}
