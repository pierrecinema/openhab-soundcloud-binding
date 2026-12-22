package org.openhab.binding.soundcloud.internal.handler;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Runs scheduled tasks when the test moves the time forward. */
class FakeExecutor {

    private static class Job {
        Runnable task;
        long at;
        long period;
        boolean cancelled;
    }

    private final List<Job> jobs = new ArrayList<>();
    long now = 1000;

    final ScheduledExecutorService service = (ScheduledExecutorService) Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class[] { ScheduledExecutorService.class }, (p, method, a) -> {
                Job job = new Job();
                job.task = (Runnable) a[0];
                switch (method.getName()) {
                    case "execute" -> job.at = now;
                    case "schedule" -> job.at = now + ((TimeUnit) a[2]).toMillis((long) a[1]);
                    case "scheduleWithFixedDelay" -> {
                        job.at = now + ((TimeUnit) a[3]).toMillis((long) a[1]);
                        job.period = ((TimeUnit) a[3]).toMillis((long) a[2]);
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                }
                jobs.add(job);
                return Proxy.newProxyInstance(getClass().getClassLoader(), new Class[] { ScheduledFuture.class },
                        (p2, m2, a2) -> {
                            job.cancelled = true; // only cancel() is used
                            return true;
                        });
            });

    void advance(int seconds) {
        long end = now + seconds * 1000L;
        while (true) {
            Job next = null;
            jobs.removeIf(j -> j.cancelled);
            for (Job job : jobs) {
                if (job.at <= end && (next == null || job.at < next.at)) {
                    next = job;
                }
            }
            if (next == null) {
                break;
            }
            now = Math.max(now, next.at);
            if (next.period > 0) {
                next.at = now + next.period;
            } else {
                jobs.remove(next);
            }
            next.task.run();
        }
        now = end;
    }
}
