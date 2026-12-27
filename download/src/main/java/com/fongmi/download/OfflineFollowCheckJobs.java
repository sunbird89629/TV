package com.fongmi.download;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
        boolean cancelled;
        boolean committing;
        boolean finished;
        volatile java.util.concurrent.Future<?> future;

        Job(String key) {
            this.key = key;
        }
    }

    record Join(Job job, boolean created) {
    }

    private final Map<String, Job> active = new HashMap<>();

    synchronized Join joinOrCreate(String key, Object subscriber) {
        Job job = active.get(key);
        boolean created = false;
        if (job == null || job.cancelled || job.finished || job.committing) {
            job = new Job(key);
            active.put(key, job);
            created = true;
        }
        job.subscribers.add(subscriber);
        return new Join(job, created);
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
