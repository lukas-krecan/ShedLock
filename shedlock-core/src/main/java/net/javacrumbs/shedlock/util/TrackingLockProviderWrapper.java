package net.javacrumbs.shedlock.util;

import static java.util.Collections.newSetFromMap;
import static java.util.Collections.synchronizedSet;

import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import net.javacrumbs.shedlock.core.ClockProvider;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;

/**
 * Wraps a LockProvider and keeps track of active locks. You can use the getActiveLocks() method
 * to obtain the list of active locks. Unlocking the returned locks will most likely lead to unpredictable
 * results - the lock will be released another node can get the lock while the original task is still running.
 */
public class TrackingLockProviderWrapper implements LockProvider {
    private final LockProvider wrapped;
    private final Set<SimpleLock> activeLocks = synchronizedSet(identityHashSet());

    public TrackingLockProviderWrapper(LockProvider wrapped) {
        this.wrapped = wrapped;
    }

    @Override
    public Optional<SimpleLock> lock(LockConfiguration lockConfiguration) {
        Optional<SimpleLock> result = wrapped.lock(lockConfiguration);
        if (result.isPresent()) {
            SimpleLock wrappedLock = new SimpleLockWrapper(result.get(), lockConfiguration);
            activeLocks.add(wrappedLock);
            return Optional.of(wrappedLock);
        } else {
            return Optional.empty();
        }
    }

    public Collection<SimpleLock> getActiveLocks() {
        synchronized (activeLocks) {
            Set<SimpleLock> snapshot = identityHashSet();
            snapshot.addAll(activeLocks);
            return Collections.unmodifiableSet(snapshot);
        }
    }

    private static Set<SimpleLock> identityHashSet() {
        return newSetFromMap(new IdentityHashMap<>());
    }

    private class SimpleLockWrapper implements SimpleLockWithConfiguration {
        private final SimpleLock wrappedLock;
        private final LockConfiguration lockConfiguration;
        private final AtomicBoolean locked = new AtomicBoolean(true);

        private SimpleLockWrapper(SimpleLock wrappedLock, LockConfiguration lockConfiguration) {
            this.wrappedLock = wrappedLock;
            this.lockConfiguration = lockConfiguration;
        }

        @Override
        public void unlock() {
            try {
                // Unlocking only once - unlocking twice is dangerous as it's likely that the second unlock will
                // unlock a lock held by another process
                if (locked.compareAndSet(true, false)) {
                    wrappedLock.unlock();
                }
            } finally {
                activeLocks.remove(this);
            }
        }

        @Override
        public Optional<SimpleLock> extend(Duration lockAtMostFor, Duration lockAtLeastFor) {
            Optional<SimpleLock> result = wrappedLock.extend(lockAtMostFor, lockAtLeastFor);
            if (result.isPresent()) {
                // The extended lock replaces this one, so track it instead. Otherwise this lock would
                // stay active forever, as the caller unlocks only the extended lock.
                SimpleLock extendedLock = new SimpleLockWrapper(
                        result.get(),
                        new LockConfiguration(
                                ClockProvider.now(), lockConfiguration.getName(), lockAtMostFor, lockAtLeastFor));
                synchronized (activeLocks) {
                    activeLocks.add(extendedLock);
                    activeLocks.remove(this);
                }
                locked.set(false);
                return Optional.of(extendedLock);
            }
            return result;
        }

        @Override
        public LockConfiguration getLockConfiguration() {
            return lockConfiguration;
        }
    }
}
