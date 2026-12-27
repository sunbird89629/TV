package com.fongmi.download;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;

/**
 * Pure shared-check coordination. Several callers that ask about the same follow share one job;
 * cancelling one caller removes only its subscription. The underlying job is invalidated only
 * when its last subscriber leaves before the main-thread commit begins. Once a commit starts it
 * owns the job, so a late cancel can never leave a partial write or deliver a stale result.
 */
final class OfflineFollowCheckJobs {

    static final class Job {
        final String key;
        final List<Object> subscribers = new ArrayList<>();
        // Read by the fetch worker and the main thread; writes are serialized by this object.
        volatile boolean cancelled;
        volatile boolean committing;
        volatile boolean finished;
        // True when at least one caller asked for a scheduled/background check, so discovery
        // may post a system notification. Foreground-only checks stay in-app.
        volatile boolean background;
        volatile Future<?> future;

        Job(String key) {
            this(key, false);
        }

        Job(String key, boolean background) {
            this.key = key;
            this.background = background;
        }
    }

    record Join(Job job, boolean created) {
    }

    private final Map<String, Job> active = new HashMap<>();

    synchronized Join joinOrCreate(String key, Object subscriber) {
        return joinOrCreate(key, subscriber, false);
    }

    synchronized Join joinOrCreate(String key, Object subscriber, boolean background) {
        Job job = active.get(key);
        boolean created = false;
        if (job == null || job.cancelled || job.finished || job.committing) {
            job = new Job(key, background);
            active.put(key, job);
            created = true;
        } else if (background) {
            job.background = true;
        }
        job.subscribers.add(subscriber);
        return new Join(job, created);
    }

    /**
     * Publishes the submitted future atomically with the cancellation check. A cancellation that
     * arrived before the future was available still cancels it here instead of letting the old
     * fetch continue as an orphan.
     */
    synchronized void attachFuture(Job job, Future<?> future) {
        if (job == null) return;
        job.future = future;
        if (future != null && job.cancelled) future.cancel(true);
    }

    /**
     * Removes one caller. Returns true only when this was the last subscriber and the job was
     * invalidated before commit; a commit already in progress is never torn in half.
     */
    synchronized boolean cancel(Job job, Object subscriber) {
        if (job == null || subscriber == null) return false;
        if (!job.subscribers.remove(subscriber)) return false;
        if (job.finished || job.committing) return false;
        if (!job.subscribers.isEmpty()) return false;
        job.cancelled = true;
        active.remove(job.key, job);
        return true;
    }

    /** Claims the commit boundary for this job, or returns null when it was invalidated. */
    synchronized List<Object> beginCommit(Job job) {
        if (job == null || job.cancelled || job.finished || job.committing) return null;
        if (active.get(job.key) != job) return null;
        if (job.subscribers.isEmpty()) {
            job.cancelled = true;
            active.remove(job.key, job);
            return null;
        }
        job.committing = true;
        return new ArrayList<>(job.subscribers);
    }

    /** Marks a committed job done and removes it so the next open starts a fresh check. */
    synchronized void finishCommit(Job job) {
        if (job == null) return;
        job.finished = true;
        job.subscribers.clear();
        active.remove(job.key, job);
    }

    /** Releases a job without committing, for example when the fetch could not be scheduled. */
    synchronized void abandon(Job job) {
        if (job == null) return;
        job.cancelled = true;
        if (!job.committing && !job.finished) {
            job.subscribers.clear();
            active.remove(job.key, job);
        }
    }

    synchronized boolean isChecking(String key) {
        Job job = active.get(key);
        return job != null && !job.cancelled && !job.finished;
    }

    synchronized int subscriberCount(Job job) {
        return job == null ? 0 : job.subscribers.size();
    }
}
