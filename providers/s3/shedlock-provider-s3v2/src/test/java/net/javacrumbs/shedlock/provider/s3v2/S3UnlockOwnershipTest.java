package net.javacrumbs.shedlock.provider.s3v2;

import static java.time.Duration.ZERO;
import static java.time.Duration.ofMinutes;
import static net.javacrumbs.shedlock.core.ClockProvider.now;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import net.javacrumbs.shedlock.core.LockConfiguration;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

class S3UnlockOwnershipTest {
    private final ObjectStore store = new ObjectStore();
    private final LockConfiguration live = new LockConfiguration(now(), "job", ofMinutes(10), ZERO);

    private S3StorageAccessor host(String hostname) {
        return new S3StorageAccessor(store, "test", "locks/") {
            @Override
            protected String getHostname() {
                return hostname;
            }
        };
    }

    @Test
    void lateUnlockCannotReleaseAnotherHostsLock() {
        var expired = new LockConfiguration(now().minus(ofMinutes(20)), "job", ofMinutes(10), ZERO);
        var a = host("A");
        var b = host("B");
        var c = host("C");
        assertThat(a.insertRecord(expired)).isTrue();
        assertThat(b.updateRecord(live)).isTrue();
        var acquired = store.object.orElseThrow();
        assertThat(acquired.metadata().get("locked-by")).isEqualTo("B");
        assertThat(acquired.metadata().get("lock-until"))
                .isEqualTo(live.getLockAtMostUntil().toString());

        a.unlock(expired);

        assertThat(store.object.orElseThrow()).isSameAs(acquired);
        assertThat(store.puts).isEqualTo(2);
        assertThat(c.updateRecord(live)).isFalse();
        b.unlock(live);
        assertThat(c.updateRecord(live)).isTrue();
        assertThat(store.object.orElseThrow().metadata().get("locked-by")).isEqualTo("C");
    }

    @Test
    void unlockDoesNotCreateAMissingLock() {
        host("A").unlock(live);
        assertThat(store.puts).isZero();
    }

    @Test
    void conflictingConditionalWriteIsNotRetried() {
        var a = host("A");
        assertThat(a.insertRecord(live)).isTrue();
        var original = store.object.orElseThrow();
        for (int status : new int[] {412, 409}) {
            store.conflict = status;
            int attempts = store.puts;
            a.unlock(live);
            assertThat(store.puts).isEqualTo(attempts + 1);
            assertThat(store.object.orElseThrow()).isSameAs(original);
        }
    }

    // One S3 key, no credentials or network. Every accepted write changes the ETag.
    private static final class ObjectStore implements S3Client {
        private Optional<HeadObjectResponse> object = Optional.empty();
        private int puts;
        private int conflict;

        @Override
        public HeadObjectResponse headObject(HeadObjectRequest request) {
            return object.orElseThrow(
                    () -> S3Exception.builder().statusCode(404).build());
        }

        @Override
        public PutObjectResponse putObject(PutObjectRequest request, RequestBody body) {
            puts++;
            if (object.isEmpty()) {
                assertThat(request.ifNoneMatch()).isEqualTo("*");
            } else {
                assertThat(request.ifMatch()).isEqualTo(object.orElseThrow().eTag());
            }
            if (conflict != 0) {
                throw S3Exception.builder().statusCode(conflict).build();
            }
            var written = HeadObjectResponse.builder()
                    .metadata(request.metadata())
                    .eTag("version-" + puts)
                    .build();
            object = Optional.of(written);
            return PutObjectResponse.builder().eTag(written.eTag()).build();
        }

        @Override
        public String serviceName() {
            return "s3";
        }

        @Override
        public void close() {}
    }
}
