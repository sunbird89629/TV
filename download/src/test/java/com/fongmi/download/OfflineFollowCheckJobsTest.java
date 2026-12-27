package com.fongmi.download;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

public class OfflineFollowCheckJobsTest {

    @Test
    public void sameFollowCallersShareOneJob() {
        OfflineFollowCheckJobs jobs = new OfflineFollowCheckJobs();
        Object dialog = new Object();
        Object checkAll = new Object();

        OfflineFollowCheckJobs.Join first = jobs.joinOrCreate("follow-1", dialog);
        OfflineFollowCheckJobs.Join second = jobs.joinOrCreate("follow-1", checkAll);

        assertTrue(first.created());
        assertFalse(second.created());
        assertSame(first.job(), second.job());
        assertTrue(jobs.isChecking("follow-1"));
        assertTrue(jobs.subscriberCount(first.job()) == 2);
    }

    @Test
    public void closingDialogDoesNotCancelIndependentWaiter() {
        OfflineFollowCheckJobs jobs = new OfflineFollowCheckJobs();
        Object dialog = new Object();
        Object independent = new Object();
        OfflineFollowCheckJobs.Job job = jobs.joinOrCreate("follow-1", dialog).job();
        jobs.joinOrCreate("follow-1", independent);

        assertFalse(jobs.cancel(job, dialog));
        assertFalse(job.cancelled);
        assertTrue(jobs.isChecking("follow-1"));
        List<Object> subscribers = jobs.beginCommit(job);
        assertTrue(subscribers != null && subscribers.size() == 1 && subscribers.get(0) == independent);
    }

    @Test
    public void cancellingLastWaiterInvalidatesBeforeCommit() {
        OfflineFollowCheckJobs jobs = new OfflineFollowCheckJobs();
        Object dialog = new Object();
        OfflineFollowCheckJobs.Job job = jobs.joinOrCreate("follow-1", dialog).job();

        assertTrue(jobs.cancel(job, dialog));
        assertTrue(job.cancelled);
        assertFalse(jobs.isChecking("follow-1"));
        assertNull(jobs.beginCommit(job));
    }

    @Test
    public void cancelledCheckAllowsFreshJobOnReopen() {
        OfflineFollowCheckJobs jobs = new OfflineFollowCheckJobs();
        Object dialog = new Object();
        OfflineFollowCheckJobs.Job oldJob = jobs.joinOrCreate("follow-1", dialog).job();
        assertTrue(jobs.cancel(oldJob, dialog));

        Object reopened = new Object();
        OfflineFollowCheckJobs.Join next = jobs.joinOrCreate("follow-1", reopened);

        assertTrue(next.created());
        assertNotSame(oldJob, next.job());
        assertFalse(next.job().cancelled);
        assertNull(jobs.beginCommit(oldJob));
        List<Object> subscribers = jobs.beginCommit(next.job());
        assertTrue(subscribers != null && subscribers.size() == 1 && subscribers.get(0) == reopened);
        jobs.finishCommit(next.job());
        assertFalse(jobs.isChecking("follow-1"));
    }

    @Test
    public void cancelAfterCommitBoundaryCannotTearDownCommittedJob() {
        OfflineFollowCheckJobs jobs = new OfflineFollowCheckJobs();
        Object dialog = new Object();
        OfflineFollowCheckJobs.Job job = jobs.joinOrCreate("follow-1", dialog).job();
        assertTrue(jobs.beginCommit(job) != null);

        assertFalse(jobs.cancel(job, dialog));
        assertFalse(job.cancelled);
        assertNull(jobs.beginCommit(job));
        jobs.finishCommit(job);
        assertFalse(jobs.isChecking("follow-1"));
    }
}
