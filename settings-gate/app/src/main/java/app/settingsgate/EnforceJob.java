package app.settingsgate;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

/** Backstop: every ~15 minutes, re-apply the lock in case an alarm was missed. */
public class EnforceJob extends JobService {
    private static final int JOB_ID = 42;

    static void schedule(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null || js.getPendingJob(JOB_ID) != null) return;
        try {
            js.schedule(new JobInfo.Builder(JOB_ID, new ComponentName(c, EnforceJob.class))
                .setPeriodic(15 * 60_000L)
                .setPersisted(true)
                .build());
        } catch (RuntimeException e) {
            // e.g. very early in boot; the next enforce() call schedules it.
        }
    }

    static void cancel(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js != null) js.cancel(JOB_ID);
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        Gate.enforce(this);
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
}
