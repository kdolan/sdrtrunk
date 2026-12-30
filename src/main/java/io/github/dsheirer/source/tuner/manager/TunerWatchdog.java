/*
 * *****************************************************************************
 * Copyright (C) 2014-2026 Dennis Sheirer
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>
 * ****************************************************************************
 */

package io.github.dsheirer.source.tuner.manager;

import io.github.dsheirer.source.tuner.Tuner;
import io.github.dsheirer.source.tuner.TunerController;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Finds tuners that stopped delivering samples without reporting an error, e.g. when a USB hub locks up, and tries to
 * get failed tuners running again.
 *
 * A tuner that fails, for whatever reason, has its channels restarted on the other tuners as far as those can take
 * them.  The others wait until a tuner is available again.
 */
class TunerWatchdog
{
    private static final Logger mLog = LoggerFactory.getLogger(TunerWatchdog.class);
    private static final long CHECK_SECONDS = 5;
    /**
     * Time without samples that means that the tuner failed.  Longer than any retuning or change of settings takes.
     */
    static final long STALL_MILLIS = 15_000;
    /**
     * Longest wait for a failed tuner to release its device
     */
    private static final long STOP_MILLIS = 20_000;
    private static final long MAXIMUM_RETRY_MINUTES = 30;
    /**
     * A tuner that ran this long since its last failure starts again with the shortest retry
     */
    private static final long HEALTHY_MILLIS = TimeUnit.MINUTES.toMillis(30);

    private final Supplier<List<DiscoveredTuner>> mTuners;
    private final Predicate<DiscoveredTuner> mWatched;
    private final Consumer<Object> mEvents;
    private final Map<DiscoveredTuner,Failures> mFailures = new ConcurrentHashMap<>();
    //When the stalled tuners failed, until their change of status is processed
    private final Map<DiscoveredTuner,Long> mStalled = new ConcurrentHashMap<>();
    private ScheduledExecutorService mExecutor;
    private long mLastCheck;

    private record Failures(int count, long last)
    {
    }

    /**
     * Constructs an instance
     * @param tuners supplies the discovered tuners
     * @param watched tells which tuners are hardware that is expected to deliver samples
     * @param events receives the notifications
     */
    TunerWatchdog(Supplier<List<DiscoveredTuner>> tuners, Predicate<DiscoveredTuner> watched, Consumer<Object> events)
    {
        mTuners = tuners;
        mWatched = watched;
        mEvents = events;
    }

    synchronized void start()
    {
        if(mExecutor == null)
        {
            mLastCheck = System.nanoTime();
            mExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "sdrtrunk tuner watchdog");
                thread.setDaemon(true);
                return thread;
            });
            mExecutor.scheduleWithFixedDelay(this::check, CHECK_SECONDS, CHECK_SECONDS, TimeUnit.SECONDS);
        }
    }

    synchronized void stop()
    {
        if(mExecutor != null)
        {
            mExecutor.shutdownNow();
            mExecutor = null;
        }
    }


    private void check()
    {
        try
        {
            long now = System.nanoTime();
            long elapsed = TimeUnit.NANOSECONDS.toMillis(now - mLastCheck);
            mLastCheck = now;

            //After the computer slept, or was stuck itself, the tuners get another chance
            if(elapsed < STALL_MILLIS - 1000)
            {
                check(STALL_MILLIS);
            }
        }
        catch(Throwable t)
        {
            mLog.error("Error while checking the tuners", t);
        }
    }

    /**
     * Fails the tuners that are in use and delivered no samples for a time
     */
    void check(long stallMillis)
    {
        for(DiscoveredTuner discovered: mTuners.get())
        {
            Tuner tuner = discovered.getTuner();
            TunerController controller = tuner != null && mWatched.test(discovered) ? tuner.getTunerController() : null;

            if(controller != null && controller.getMillisWithoutSamples() >= stallMillis)
            {
                //Takes the tuner out of use at once, and then stops it, which can take long when its device hangs
                if(discovered.detachTuner(tuner))
                {
                    runInBackground(() -> fail(discovered, tuner, stallMillis));
                }
            }
        }
    }

    private void fail(DiscoveredTuner discovered, Tuner tuner, long stallMillis)
    {
        String message = "No samples for " + stallMillis / 1000 + " seconds";
        mLog.error("Tuner [" + discovered.getId() + "] stopped delivering samples.  Its USB connection may hang.  " +
            "Moving its channels to other tuners.");
        long failed = System.currentTimeMillis();
        Thread stopper = runInBackground(tuner::stop);

        try
        {
            stopper.join(STOP_MILLIS);
        }
        catch(InterruptedException e)
        {
            Thread.currentThread().interrupt();
        }

        if(stopper.isAlive())
        {
            mLog.error("Tuner [" + discovered.getId() + "] doesn't release its USB device");
        }

        mStalled.put(discovered, failed);
        discovered.setErrorMessage(message);
    }

    /**
     * Processes a change of a tuner's status: moves the channels of a tuner that failed, and schedules an attempt to
     * start it again
     */
    void statusChanged(DiscoveredTuner discovered, TunerStatus status)
    {
        if(status != TunerStatus.ERROR || !mWatched.test(discovered))
        {
            return;
        }

        long now = System.currentTimeMillis();
        Long stalled = mStalled.remove(discovered);
        //A tuner that reports an error stops its channels first
        long since = stalled != null ? stalled : now - STOP_MILLIS;
        runInBackground(() -> mEvents.accept(new TunerFailedNotification(discovered.getId(), since)));
        Failures failures = mFailures.compute(discovered, (key, previous) -> new Failures(
            previous == null || now - previous.last() > HEALTHY_MILLIS + getRetryMinutes(previous.count()) * 60_000 ? 1 :
                previous.count() + 1, now));
        long minutes = getRetryMinutes(failures.count());

        synchronized(this)
        {
            if(mExecutor != null)
            {
                mLog.info("Tuner [" + discovered.getId() + "] failed.  Trying to start it again in " + minutes +
                    " minute(s)");
                mExecutor.schedule(() -> runInBackground(() -> restart(discovered)), minutes, TimeUnit.MINUTES);
            }
        }
    }

    static long getRetryMinutes(int failures)
    {
        return Math.min(MAXIMUM_RETRY_MINUTES, 1L << Math.min(10, failures - 1));
    }

    /**
     * Tries to start a failed tuner.  When that fails too, the change of status schedules the next attempt.
     */
    void restart(DiscoveredTuner discovered)
    {
        if(!mTuners.get().contains(discovered) || !discovered.isEnabled() ||
           discovered.getTunerStatus() != TunerStatus.ERROR)
        {
            return;
        }

        mLog.info("Tuner [" + discovered.getId() + "] - trying to start it again");
        discovered.restart();

        if(discovered.isAvailable() && discovered.hasTuner())
        {
            mLog.info("Tuner [" + discovered.getId() + "] is running again");
            mEvents.accept(new TunerAvailableNotification(discovered.getId()));
        }
    }

    /**
     * Notes that a tuner was unplugged, after its channels stopped
     */
    void removed(DiscoveredTuner discovered)
    {
        mFailures.remove(discovered);
        long since = System.currentTimeMillis() - STOP_MILLIS;
        runInBackground(() -> mEvents.accept(new TunerFailedNotification(discovered.getId(), since)));
    }

    /**
     * Notes that a tuner was plugged in
     */
    void added(DiscoveredTuner discovered)
    {
        if(discovered.isAvailable() && discovered.hasTuner())
        {
            runInBackground(() -> mEvents.accept(new TunerAvailableNotification(discovered.getId())));
        }
    }

    private Thread runInBackground(Runnable runnable)
    {
        Thread thread = new Thread(() -> {
            try
            {
                runnable.run();
            }
            catch(Throwable t)
            {
                mLog.error("Error while handling a failed tuner", t);
            }
        }, "sdrtrunk tuner recovery");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }
}
