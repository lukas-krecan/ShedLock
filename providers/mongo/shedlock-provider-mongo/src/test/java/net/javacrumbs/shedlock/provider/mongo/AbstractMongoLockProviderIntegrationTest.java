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

import static com.mongodb.client.model.Filters.eq;
import static java.time.Duration.ZERO;
import static java.time.Duration.ofMillis;
import static java.time.Duration.ofMinutes;
import static net.javacrumbs.shedlock.provider.mongo.MongoLockProvider.DEFAULT_SHEDLOCK_COLLECTION_NAME;
import static net.javacrumbs.shedlock.provider.mongo.MongoLockProvider.ID;
import static net.javacrumbs.shedlock.provider.mongo.MongoLockProvider.LOCKED_AT;
import static net.javacrumbs.shedlock.provider.mongo.MongoLockProvider.LOCKED_BY;
import static net.javacrumbs.shedlock.provider.mongo.MongoLockProvider.LOCK_UNTIL;
import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import java.time.Instant;
import java.util.Date;
import java.util.Objects;
import java.util.Optional;
import net.javacrumbs.shedlock.core.ExtensibleLockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;
import net.javacrumbs.shedlock.test.support.AbstractExtensibleLockProviderIntegrationTest;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

@Testcontainers
public abstract class AbstractMongoLockProviderIntegrationTest extends AbstractExtensibleLockProviderIntegrationTest {

    static final String DB_NAME = "db";

    @Container
    public static final MongoDBContainer container = new MongoDBContainer("mongo:6");

    private static MongoClient mongo;

    @BeforeAll
    public static void startMongo() {
        mongo = MongoClients.create("mongodb://" + container.getHost() + ":" + container.getFirstMappedPort());
    }

    @AfterAll
    public static void stopMongo() {
        mongo.close();
    }

    @BeforeEach
    public void cleanDb() {
        getMongo().getDatabase(DB_NAME).drop();
    }

    protected abstract ExtensibleLockProvider getLockProvider(String hostname);

    @Test
    void shouldNotUnlockLockOwnedByAnotherHost() throws InterruptedException {
        ExtensibleLockProvider hostA = getLockProvider("host-a");
        ExtensibleLockProvider hostB = getLockProvider("host-b");
        ExtensibleLockProvider hostC = getLockProvider("host-c");

        Optional<SimpleLock> lockA = hostA.lock(lockConfig(LOCK_NAME1, ofMillis(50), ZERO));
        assertThat(lockA).isNotEmpty();

        Thread.sleep(150);

        Optional<SimpleLock> lockB = hostB.lock(lockConfig(LOCK_NAME1, ofMinutes(5), ZERO));
        assertThat(lockB).isNotEmpty();
        Document beforeStaleUnlock = getLockDocument(LOCK_NAME1);
        assertThat(beforeStaleUnlock.getString(LOCKED_BY)).isEqualTo("host-b");
        Date lockUntilBefore = beforeStaleUnlock.getDate(LOCK_UNTIL);

        lockA.get().unlock();

        assertLocked(LOCK_NAME1);
        Document afterStaleUnlock = getLockDocument(LOCK_NAME1);
        assertThat(afterStaleUnlock.getString(LOCKED_BY)).isEqualTo("host-b");
        assertThat(afterStaleUnlock.getDate(LOCK_UNTIL)).isEqualTo(lockUntilBefore);
        assertThat(hostC.lock(lockConfig(LOCK_NAME1, ofMinutes(5), ZERO))).isEmpty();

        lockB.get().unlock();
        assertUnlocked(LOCK_NAME1);

        Optional<SimpleLock> lockC = hostC.lock(lockConfig(LOCK_NAME1, ofMinutes(5), ZERO));
        assertThat(lockC).isNotEmpty();
        assertThat(getLockDocument(LOCK_NAME1).getString(LOCKED_BY)).isEqualTo("host-c");
        lockC.get().unlock();
    }

    @Override
    protected void assertUnlocked(String lockName) {
        Document lockDocument = getLockDocument(lockName);
        Instant lockUntil = ((Date) Objects.requireNonNull(lockDocument.get(LOCK_UNTIL))).toInstant();
        Instant lockedAt = ((Date) Objects.requireNonNull(lockDocument.get(LOCKED_AT))).toInstant();
        assertThat(lockUntil).isBeforeOrEqualTo(now());
        assertThat(lockedAt).isBeforeOrEqualTo(now());
        assertThat((String) lockDocument.get(LOCKED_BY)).isNotEmpty();
    }

    private Instant now() {
        return Instant.now();
    }

    @Override
    protected void assertLocked(String lockName) {
        Document lockDocument = getLockDocument(lockName);
        Instant lockUntil = ((Date) Objects.requireNonNull(lockDocument.get(LOCK_UNTIL))).toInstant();
        Instant lockedAt = ((Date) Objects.requireNonNull(lockDocument.get(LOCKED_AT))).toInstant();
        assertThat(lockUntil).isAfter(now());
        assertThat(lockedAt).isBeforeOrEqualTo(now());
        assertThat((String) lockDocument.get(LOCKED_BY)).isNotEmpty();
    }

    protected MongoCollection<Document> getLockCollection() {
        return getMongo().getDatabase(DB_NAME).getCollection(DEFAULT_SHEDLOCK_COLLECTION_NAME);
    }

    private Document getLockDocument(String lockName) {
        return getLockCollection().find(eq(ID, lockName)).first();
    }

    static MongoClient getMongo() {
        return mongo;
    }
}
