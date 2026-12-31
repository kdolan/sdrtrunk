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

package io.github.dsheirer.signallog;

import io.github.dsheirer.controller.channel.Channel;
import io.github.dsheirer.controller.channel.ChannelModel;
import io.github.dsheirer.module.survey.SurveyConfiguration;
import io.github.dsheirer.module.survey.SurveyEngine;
import io.github.dsheirer.module.survey.SurveyModel;
import io.github.dsheirer.module.survey.SurveyReference;
import io.github.dsheirer.module.survey.SurveyResults;
import io.github.dsheirer.service.radioreference.RadioReferenceFrequencyIndex;
import io.github.dsheirer.settings.Setting;
import io.github.dsheirer.source.config.SourceConfigTuner;
import io.github.dsheirer.source.config.SourceConfigTunerMultipleFrequency;
import io.github.dsheirer.source.tuner.Tuner;
import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;
import javafx.application.Platform;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Builds a lasting record of the signals that a tuner receives: surveys the configured frequency ranges for as long as
 * the application runs, and adds what each survey finds to the signal log.
 *
 * The signal log takes its tuner for itself, before the channels start, and never uses another one.
 */
public class SignalLogService
{
    private static final Logger mLog = LoggerFactory.getLogger(SignalLogService.class);
    private static final DateTimeFormatter FOLDER_TIME = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
    private static final String FOLDER = "signal-log";
    private static final String DATABASE = "signals";
    private static final Duration STORE_INTERVAL = Duration.ofSeconds(30);
    private static final Duration RETRY_INTERVAL = Duration.ofMinutes(1);
    private static final long STOP_TIMEOUT_MILLIS = 15_000;
    private static final int SURVEYS_KEPT = 2;
    //Space for the baseband of the signals being analyzed, which is deleted afterwards
    private static final int MAX_DISK_MB = 512;

    private final Supplier<List<Tuner>> mTuners;
    private final ChannelModel mChannelModel;
    private final RadioReferenceFrequencyIndex mIndex;
    private final Path mSurveysFolder;
    private final SignalStore mStore;
    private final Object mSignal = new Object();
    private SignalLogConfiguration mConfiguration;
    private Thread mThread;
    private volatile boolean mStopped;
    private volatile Tuner mTuner;
    private volatile SurveyEngine mEngine;
    private volatile Status mStatus = new Status(State.OFF, null, null, 0);

    /**
     * What the signal log is doing
     */
    public enum State
    {
        OFF,
        WAITING,
        RUNNING
    }

    /**
     * Status of the signal log
     * @param state of the signal log
     * @param message with more detail, or null
     * @param tuner in use, or null
     * @param since the current survey started, in milliseconds since the epoch, or 0
     */
    public record Status(State state, String message, String tuner, long since)
    {
    }

    /**
     * Constructs an instance
     * @param tuners supplies the tuners that are running
     * @param channelModel for the channels that are already monitored
     * @param index of the radio reference listings, or null
     * @param databaseFolder for the signal log's database
     * @param surveysFolder for the results of the running survey
     */
    public SignalLogService(Supplier<List<Tuner>> tuners, ChannelModel channelModel,
                            RadioReferenceFrequencyIndex index, Path databaseFolder, Path surveysFolder)
    {
        mTuners = tuners;
        mChannelModel = channelModel;
        mIndex = index;
        mSurveysFolder = surveysFolder.resolve(FOLDER);
        mStore = new SignalStore(databaseFolder.resolve(DATABASE));
        mConfiguration = SignalLogConfiguration.fromJson(Setting.SIGNAL_LOG_CONFIGURATION.get((String)null));
    }

    public SignalStore getStore()
    {
        return mStore;
    }

    public Status getStatus()
    {
        Status status = mStatus;
        SurveyEngine engine = mEngine;
        String paused = engine != null && status.state() == State.RUNNING ? engine.getPauseReason() : null;
        return paused != null ? new Status(status.state(), paused, status.tuner(), status.since()) : status;
    }

    public synchronized SignalLogConfiguration getConfiguration()
    {
        return mConfiguration;
    }

    /**
     * Preferred names of the tuners that can be chosen
     */
    public List<String> getTuners()
    {
        return mTuners.get().stream().map(Tuner::getPreferredName).toList();
    }

    /**
     * Changes the settings, and starts, stops or restarts the signal log to match.
     * @throws IllegalArgumentException when the settings aren't valid
     */
    public void configure(SignalLogConfiguration configuration)
    {
        String problem = configuration.check();

        if(problem != null)
        {
            throw new IllegalArgumentException(problem);
        }

        stop();

        synchronized(this)
        {
            mConfiguration = configuration;
            Setting.SIGNAL_LOG_CONFIGURATION.put(configuration.toJson());
        }

        start();
    }

    /**
     * Starts the signal log, when it's enabled.
     */
    public synchronized void start()
    {
        if(!mConfiguration.enabled() || mThread != null)
        {
            return;
        }

        startIndex();
        mStopped = false;
        SignalLogConfiguration configuration = mConfiguration;
        setStatus(State.WAITING, "Starting", null, 0);
        mThread = new Thread(() -> run(configuration), "sdrtrunk signal log");
        mThread.setDaemon(true);
        mThread.start();
    }

    /**
     * The listings are looked up in the index, which the desktop views start only when they're shown
     */
    private void startIndex()
    {
        if(mIndex != null && !GraphicsEnvironment.isHeadless())
        {
            Platform.runLater(mIndex::start);
        }
    }

    /**
     * Waits until the signal log has its tuner, so that no channel takes the tuner first.
     * @param timeoutMillis to wait at most
     */
    public void awaitTuner(long timeoutMillis)
    {
        long deadline = System.currentTimeMillis() + timeoutMillis;

        synchronized(mSignal)
        {
            while(mStatus.state() == State.WAITING && mStatus.tuner() == null && "Starting".equals(mStatus.message()) &&
                System.currentTimeMillis() < deadline)
            {
                try
                {
                    mSignal.wait(Math.max(1, deadline - System.currentTimeMillis()));
                }
                catch(InterruptedException e)
                {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        //The survey reserves the tuner on its own thread
        while(mStatus.state() == State.RUNNING && mTuner != null && !mTuner.isReserved() &&
            System.currentTimeMillis() < deadline)
        {
            try
            {
                Thread.sleep(50);
            }
            catch(InterruptedException e)
            {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Stops the signal log and stores what the running survey found.
     */
    public void stop()
    {
        Thread thread;

        synchronized(this)
        {
            thread = mThread;
            mThread = null;
        }

        if(thread != null)
        {
            mStopped = true;

            synchronized(mSignal)
            {
                mSignal.notifyAll();
            }

            try
            {
                thread.join(STOP_TIMEOUT_MILLIS + 5_000);
            }
            catch(InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
        }

        setStatus(State.OFF, null, null, 0);
    }

    /**
     * Stops the signal log and closes its database.  Called at shutdown.
     */
    public void dispose()
    {
        stop();
        mStore.close();
    }

    private void setStatus(State state, String message, String tuner, long since)
    {
        synchronized(mSignal)
        {
            mStatus = new Status(state, message, tuner, since);
            mSignal.notifyAll();
        }
    }

    /**
     * Waits, or returns early when the signal log is stopped.
     */
    private void pause(Duration duration)
    {
        long deadline = System.currentTimeMillis() + duration.toMillis();

        synchronized(mSignal)
        {
            while(!mStopped && System.currentTimeMillis() < deadline)
            {
                try
                {
                    mSignal.wait(Math.max(1, deadline - System.currentTimeMillis()));
                }
                catch(InterruptedException e)
                {
                    mStopped = true;
                }
            }
        }
    }

    private void run(SignalLogConfiguration configuration)
    {
        while(!mStopped)
        {
            String problem;

            try
            {
                problem = survey(configuration);
            }
            catch(Exception e)
            {
                mLog.error("Signal log error", e);
                problem = "Error: " + e.getMessage();
            }

            if(problem != null && !mStopped)
            {
                if(!problem.equals(mStatus.message()))
                {
                    mLog.warn("Signal log is waiting - " + problem);
                }

                setStatus(State.WAITING, problem, null, 0);
                pause(RETRY_INTERVAL);
            }
        }
    }

    /**
     * Runs one survey.
     * @return why it couldn't run or ended early, or null when it ran for its whole session or was stopped
     */
    private String survey(SignalLogConfiguration configuration) throws IOException, SQLException
    {
        Tuner tuner = mTuners.get().stream()
            .filter(available -> configuration.tuner().equalsIgnoreCase(available.getPreferredName()))
            .findFirst().orElse(null);

        if(tuner == null)
        {
            return "Tuner " + configuration.tuner() + " isn't available.  Check that it's connected and enabled.";
        }

        if(tuner.getChannelSourceManager() != null && tuner.getChannelSourceManager().getTunerChannelCount() > 0)
        {
            return "Channels are using tuner " + configuration.tuner() + ".  Stop them, or choose another tuner.";
        }

        if(tuner.isReserved())
        {
            return "Tuner " + configuration.tuner() + " is in use by " + tuner.getReservation();
        }

        mStore.prune(System.currentTimeMillis());
        mStore.consolidate(SignalLogSession.SAME_USER_TOLERANCE_HZ);
        deleteOldSurveys();
        SurveyModel model = SurveyModel.create(mSurveysFolder.resolve(LocalDateTime.now().format(FOLDER_TIME)),
            getSurveyConfiguration(configuration));
        SurveyEngine engine = new SurveyEngine(tuner, model);
        SignalLogSession session = new SignalLogSession(mStore);
        long start = System.currentTimeMillis();
        long end = start + Duration.ofHours(configuration.sessionHours()).toMillis();
        mTuner = tuner;
        mEngine = engine;
        engine.start();
        setStatus(State.RUNNING, null, configuration.tuner(), start);
        mLog.info("Signal log is surveying with tuner " + configuration.tuner());

        try
        {
            while(!mStopped && engine.isRunning() && System.currentTimeMillis() < end)
            {
                pause(STORE_INTERVAL);
                store(session, model);
            }
        }
        finally
        {
            boolean ended = !engine.isRunning();
            engine.stopAndWait(STOP_TIMEOUT_MILLIS);
            mTuner = null;
            mEngine = null;
            store(session, model);

            if(ended && !mStopped)
            {
                SurveyResults results = model.getResults();
                return "The survey ended early: " + results.getStateMessage();
            }
        }

        return null;
    }

    /**
     * Stores the survey's results.  A failure is logged and made up for the next time.
     */
    private void store(SignalLogSession session, SurveyModel model)
    {
        try
        {
            session.merge(model.getEntries(0, Long.MAX_VALUE));
        }
        catch(SQLException | RuntimeException e)
        {
            mLog.error("Unable to store the signal log", e);
        }
    }

    static SurveyConfiguration getSurveyConfiguration(SignalLogConfiguration configuration)
    {
        SurveyConfiguration survey = new SurveyConfiguration();
        survey.setName("Signal log");
        survey.setTunerName(configuration.tuner());
        survey.setRanges(configuration.ranges().stream()
            .map(range -> new SurveyConfiguration.FrequencyRange(range.minimum(), range.maximum())).toList());
        survey.setRunMode(SurveyConfiguration.RunMode.CONTINUOUS);
        survey.setKeepIdentifiedBaseband(false);
        survey.setKeepUnknownBaseband(false);
        survey.setMaxDiskMB(MAX_DISK_MB);
        return survey;
    }

    /**
     * Deletes all but the last surveys.  Their results are in the signal log.
     */
    private void deleteOldSurveys() throws IOException
    {
        if(!Files.isDirectory(mSurveysFolder))
        {
            return;
        }

        List<Path> surveys;

        try(Stream<Path> folders = Files.list(mSurveysFolder))
        {
            surveys = folders.filter(folder -> folder.getFileName().toString().matches("\\d{8}_\\d{6}"))
                .sorted(Comparator.reverseOrder()).skip(SURVEYS_KEPT).toList();
        }

        for(Path survey: surveys)
        {
            try(Stream<Path> files = Files.walk(survey))
            {
                for(Path file: files.sorted(Comparator.reverseOrder()).toList())
                {
                    Files.deleteIfExists(file);
                }
            }
            catch(IOException e)
            {
                mLog.warn("Unable to delete the old survey [" + survey + "]: " + e.getMessage());
            }
        }
    }

    /**
     * Indicates if the radio reference listings can be looked up.  When they can't, a signal without a listing doesn't
     * mean that it isn't listed.
     */
    public boolean isReferenceAvailable()
    {
        return mIndex != null && mIndex.isAvailable();
    }

    /**
     * Compares a user of a frequency with the radio reference listings around the frequency.
     * @param frequency in Hertz
     * @param identity of the user, or null for a signal that isn't identified
     * @return best comparison, or null when the listings can't be looked up
     */
    public SurveyReference.Comparison compare(long frequency, SignalIdentity identity)
    {
        return isReferenceAvailable() ? SignalReference.compare(frequency, identity,
            mIndex.lookup(frequency, SignalLogSession.SAME_USER_TOLERANCE_HZ), mIndex::getSite) : null;
    }

    /**
     * Assesses how reliable the signals are.
     * @param signals all the signals of the log
     * @return quality by the signal's id
     */
    public Map<Long,SignalQuality> assess(List<LoggedSignal> signals)
    {
        return SignalQuality.assess(signals, (signal, identity) -> compare(signal.frequency(), identity));
    }

    /**
     * Names of the playlist's auto-start channels on a frequency
     */
    public List<String> getMonitoredChannels(long frequency)
    {
        List<String> names = new ArrayList<>();

        if(mChannelModel != null)
        {
            for(Channel channel: new ArrayList<>(mChannelModel.getChannels()))
            {
                if(channel.isAutoStart() && getFrequencies(channel).stream()
                    .anyMatch(value -> Math.abs(value - frequency) <= SignalLogSession.TOLERANCE_HZ))
                {
                    names.add(channel.getName());
                }
            }
        }

        return names;
    }

    private static List<Long> getFrequencies(Channel channel)
    {
        if(channel.getSourceConfiguration() instanceof SourceConfigTunerMultipleFrequency multiple)
        {
            return multiple.getFrequencies();
        }

        return channel.getSourceConfiguration() instanceof SourceConfigTuner tuner ? List.of(tuner.getFrequency()) :
            List.of();
    }
}
