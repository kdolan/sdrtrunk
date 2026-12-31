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

package io.github.dsheirer.module.survey;

import io.github.dsheirer.source.tuner.SampleDropMonitor;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps a survey from taking the computer away from the channels being decoded and recorded, which always come first.
 *
 * Measures the whole computer's load once a second:
 * - below the hold level, the survey runs, with one decoding worker, or more while the computer is mostly idle
 * - at the hold level, the survey starts nothing new, and a little higher, what runs waits
 * - at the stop level, when memory is low, or when a tuner that the survey doesn't use drops samples, the survey must
 *   stop at once and give up what it holds in memory
 */
class SurveyResourceGuard implements AutoCloseable
{
    private static final Logger mLog = LoggerFactory.getLogger(SurveyResourceGuard.class);
    /**
     * Load of the whole computer at which the survey starts nothing new
     */
    static final double HOLD_CPU = 0.45;
    /**
     * Load of the whole computer, averaged over a few seconds, at which the survey stops
     */
    static final double STOP_CPU = 0.60;
    /**
     * Load at which the running analyses wait
     */
    static final double THROTTLE_CPU = 0.50;
    /**
     * Load below which more than one decoding worker may run
     */
    static final double IDLE_CPU = 0.30;
    static final double MAXIMUM_HEAP = 0.85;
    static final long MINIMUM_FREE_MEMORY = 2L * 1024 * 1024 * 1024;
    private static final int AVERAGED = 3;
    /**
     * Analyses that one worker does alone: the first ones take much more processing, on every processor, while Java
     * compiles the decoders
     */
    static final int WARM_UP = 5;
    private static final long INTERVAL_MILLIS = 1000;

    /**
     * What the survey may do
     */
    enum Level
    {
        OPEN,
        HOLD,
        STOP
    }

    /**
     * Measured load
     * @param cpu load of the whole computer from 0 to 1, or negative when unknown
     * @param heap share of the largest heap in use after garbage collection
     * @param freeMemory of the computer in bytes, or negative when unknown
     * @param dropping name of another tuner that dropped samples since the last measurement, or null
     */
    record Load(double cpu, double heap, long freeMemory, String dropping)
    {
    }

    /**
     * Replaces the measured load in tests, which must not depend on what else the computer does
     */
    static volatile Supplier<Load> sTestLoad;

    private final Supplier<Load> mSource;
    private final int mMaximumWorkers;
    private final double[] mRecent = new double[AVERAGED];
    private int mSamples;
    private int mHighHeap;
    private int mWorkers;
    private int mFinished;
    private volatile Level mLevel = Level.HOLD;
    //Set at the stop level until the survey has stopped, so that a short overload isn't missed
    private volatile boolean mStopping;
    private volatile String mStopReason = "";
    private volatile double mCpu;
    private volatile boolean mThrottled;
    private volatile String mReason = "";
    private Thread mThread;
    private long mLastDropCheck = System.nanoTime();

    /**
     * Constructs an instance that measures this computer
     * @param own drop monitor of the survey's tuner, whose drops harm only the survey, or null
     */
    SurveyResourceGuard(SampleDropMonitor own)
    {
        Supplier<Load> test = sTestLoad;
        mSource = test != null ? test : () -> measure(own);
        mMaximumWorkers = getMaximumWorkers(Runtime.getRuntime().availableProcessors());
    }

    SurveyResourceGuard(Supplier<Load> source, int maximumWorkers)
    {
        mSource = source;
        mMaximumWorkers = maximumWorkers;
    }

    /**
     * Decoding workers for a number of processors: at most a quarter of them
     */
    static int getMaximumWorkers(int processors)
    {
        return Math.max(1, processors / 4);
    }

    int getMaximumWorkers()
    {
        return mMaximumWorkers;
    }

    private Load measure(SampleDropMonitor own)
    {
        double cpu = -1;
        long free = -1;

        if(ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os)
        {
            cpu = os.getCpuLoad();
            free = os.getFreeMemorySize();
        }

        long now = System.nanoTime();
        String dropping = SampleDropMonitor.getDropping(mLastDropCheck, own);
        mLastDropCheck = now;
        return new Load(cpu, getHeapShare(), free, dropping);
    }

    /**
     * Share of the largest heap that was still in use after the last garbage collections.  What's in use now includes
     * garbage, which can fill most of the heap at any time.
     */
    private static double getHeapShare()
    {
        long used = 0;

        for(MemoryPoolMXBean pool: ManagementFactory.getMemoryPoolMXBeans())
        {
            if(pool.getType() == MemoryType.HEAP && pool.getCollectionUsage() != null)
            {
                used += pool.getCollectionUsage().getUsed();
            }
        }

        return (double)used / Runtime.getRuntime().maxMemory();
    }

    /**
     * Starts measuring
     */
    synchronized void start()
    {
        if(mThread == null)
        {
            mThread = new Thread(this::run, "sdrtrunk survey guard");
            mThread.setDaemon(true);
            mThread.start();
        }
    }

    @Override
    public synchronized void close()
    {
        if(mThread != null)
        {
            mThread.interrupt();
            mThread = null;
        }
    }

    private void run()
    {
        while(!Thread.currentThread().isInterrupted())
        {
            try
            {
                update(mSource.get());
            }
            catch(RuntimeException e)
            {
                mLog.error("Unable to measure the load for the survey", e);
            }

            try
            {
                Thread.sleep(INTERVAL_MILLIS);
            }
            catch(InterruptedException e)
            {
                return;
            }
        }
    }

    /**
     * Takes a measurement into account
     */
    synchronized void update(Load load)
    {
        //Unknown at first, and on some systems: then the workers' limit is what protects the channels
        double cpu = load.cpu() >= 0 ? load.cpu() : 0;
        mRecent[mSamples++ % AVERAGED] = cpu;
        int count = Math.min(mSamples, AVERAGED);
        double sum = 0;

        for(int x = 0; x < count; x++)
        {
            sum += mRecent[x];
        }

        double average = sum / count;
        mHighHeap = load.heap() >= MAXIMUM_HEAP ? mHighHeap + 1 : 0;
        Level level = Level.OPEN;
        String reason = "";

        if(load.dropping() != null)
        {
            level = Level.STOP;
            reason = "tuner " + load.dropping() + " dropped samples";
        }
        else if(count == AVERAGED && average >= STOP_CPU)
        {
            level = Level.STOP;
            reason = "the processor is " + Math.round(100 * average) + "% busy";
        }
        else if(mHighHeap >= AVERAGED || (load.freeMemory() >= 0 && load.freeMemory() < MINIMUM_FREE_MEMORY))
        {
            level = Level.STOP;
            reason = "memory is low";
        }
        else if(count < AVERAGED || cpu >= HOLD_CPU || average >= HOLD_CPU)
        {
            level = Level.HOLD;
            reason = "the processor is " + Math.round(100 * Math.max(cpu, average)) + "% busy";
        }

        mCpu = Math.max(cpu, average);
        mThrottled = cpu >= THROTTLE_CPU;
        mReason = reason;
        mLevel = level;

        if(level == Level.STOP && !mStopping)
        {
            mStopReason = reason;
            mStopping = true;
        }

        notifyAll();
    }

    Level getLevel()
    {
        return mLevel;
    }

    /**
     * Why the survey must hold or stop
     */
    String getReason()
    {
        return mReason;
    }

    /**
     * Indicates if the survey must stop, since the last call of clearStop()
     */
    boolean isStopping()
    {
        return mStopping;
    }

    /**
     * Why the survey must stop
     */
    String getStopReason()
    {
        return mStopReason;
    }

    /**
     * Allows the survey to start again, once it's stopped and the load is down
     */
    void clearStop()
    {
        mStopping = false;
    }

    /**
     * Waits until there's room for another decoding worker.  Call leave() afterwards.
     * @param cancelled tells when to give up
     * @return true when the worker may run
     */
    synchronized boolean enter(BooleanSupplier cancelled) throws InterruptedException
    {
        while(!cancelled.getAsBoolean())
        {
            if(mLevel == Level.OPEN && !mStopping && (mWorkers == 0 || (mWorkers < mMaximumWorkers && mCpu < IDLE_CPU && mFinished >= WARM_UP)))
            {
                mWorkers++;
                return true;
            }

            wait(200);
        }

        return false;
    }

    /**
     * Called by the running analyses again and again: waits while the computer is busy, so that a burst of other work
     * doesn't add up to a load that stops the survey.
     * @param cancelled tells when to give up
     */
    void throttle(BooleanSupplier cancelled)
    {
        if(!mThrottled)
        {
            return;
        }

        synchronized(this)
        {
            while(mThrottled && !cancelled.getAsBoolean())
            {
                try
                {
                    wait(200);
                }
                catch(InterruptedException e)
                {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    synchronized void leave()
    {
        mWorkers--;
        mFinished++;
        notifyAll();
    }
}
