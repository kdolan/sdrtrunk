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

import io.github.dsheirer.module.survey.SurveyResourceGuard.Level;
import io.github.dsheirer.module.survey.SurveyResourceGuard.Load;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The survey gives way to the channels being decoded
 */
class SurveyResourceTest
{
    static final Load IDLE = new Load(0.1, 0.2, Long.MAX_VALUE, null);
    private static final int RATE = 1_000_000;
    private static final long LOW = 155_000_000L;
    private static final long SIGNAL = LOW + 250_000;
    private static final long CARRIER = LOW + 400_000;

    @TempDir
    Path mFolder;

    private static Load cpu(double cpu)
    {
        return new Load(cpu, 0.2, Long.MAX_VALUE, null);
    }

    private static SurveyResourceGuard guard(Load... loads)
    {
        SurveyResourceGuard guard = new SurveyResourceGuard(() -> IDLE, 2);

        for(Load load: loads)
        {
            guard.update(load);
        }

        return guard;
    }

    @Test
    void levelsFollowTheLoad()
    {
        assertEquals(Level.HOLD, guard(cpu(0.1)).getLevel(), "Not measured for long enough");
        assertEquals(Level.OPEN, guard(cpu(0.1), cpu(0.1), cpu(0.44)).getLevel());
        assertEquals(Level.HOLD, guard(cpu(0.1), cpu(0.1), cpu(0.45)).getLevel());
        assertEquals(Level.HOLD, guard(cpu(0.4), cpu(0.4), cpu(0.7)).getLevel(), "One high measurement");
        assertEquals(Level.STOP, guard(cpu(0.6), cpu(0.6), cpu(0.61)).getLevel());
        assertEquals(Level.STOP, guard(cpu(0.1), cpu(0.9), cpu(0.9)).getLevel());
        Load heap = new Load(0.1, 0.9, Long.MAX_VALUE, null);
        assertEquals(Level.OPEN, guard(IDLE, IDLE, heap, heap).getLevel(), "Not for long");
        assertEquals(Level.STOP, guard(IDLE, IDLE, heap, heap, heap).getLevel());
        assertEquals(Level.STOP, guard(IDLE, IDLE, IDLE, new Load(0.1, 0.2, 1_000_000_000L, null)).getLevel());
    }

    @Test
    void droppedSamplesStopTheSurveyUntilItNoticed()
    {
        SurveyResourceGuard guard = guard(IDLE, IDLE, IDLE, new Load(0.1, 0.2, Long.MAX_VALUE, "Airspy"), IDLE);
        assertEquals(Level.OPEN, guard.getLevel());
        assertTrue(guard.isStopping());
        assertTrue(guard.getStopReason().contains("Airspy"));
        guard.clearStop();
        assertFalse(guard.isStopping());
    }

    @Test
    void decodingWorkersAreLimited() throws Exception
    {
        assertEquals(2, SurveyResourceGuard.getMaximumWorkers(8));
        assertEquals(1, SurveyResourceGuard.getMaximumWorkers(2));
        SurveyResourceGuard guard = guard(IDLE, IDLE, IDLE);
        assertTrue(guard.enter(attempts(1)));
        assertFalse(guard.enter(attempts(1)), "One worker while the decoders warm up");
        guard.leave();

        for(int x = 1; x < SurveyResourceGuard.WARM_UP; x++)
        {
            assertTrue(guard.enter(attempts(1)));
            guard.leave();
        }

        assertTrue(guard.enter(attempts(1)));
        assertTrue(guard.enter(attempts(1)), "The computer is mostly idle");
        assertFalse(guard.enter(attempts(1)), "A quarter of the processors");
        guard.leave();
        guard.update(cpu(0.4));
        assertFalse(guard.enter(attempts(1)), "One is enough when it isn't idle");
        guard.leave();
        assertTrue(guard.enter(attempts(1)));
        guard.leave();
        guard.update(cpu(0.5));
        assertFalse(guard.enter(attempts(1)), "Nothing new when it's busy");
    }

    /**
     * Gives up after a number of attempts
     */
    private static BooleanSupplier attempts(int count)
    {
        int[] left = {count};
        return () -> left[0]-- <= 0;
    }

    @Test
    void promisingSignalsAreDecodedFirst()
    {
        PriorityQueue<SurveyEngine.DecodeTask> queue = new PriorityQueue<>();
        SurveyEngine.DecodeTask tried = new SurveyEngine.DecodeTask(() -> null, 1, 40, 1);
        SurveyEngine.DecodeTask weak = new SurveyEngine.DecodeTask(() -> null, 0, 13, 2);
        SurveyEngine.DecodeTask strong = new SurveyEngine.DecodeTask(() -> null, 0, 30, 3);
        SurveyEngine.DecodeTask later = new SurveyEngine.DecodeTask(() -> null, 0, 30, 4);
        queue.addAll(List.of(tried, later, weak, strong));
        assertEquals(List.of(strong, later, weak, tried), List.of(queue.poll(), queue.poll(), queue.poll(),
            queue.poll()));
    }

    @Test
    void bufferIsBoundedAndSavesRecordings() throws Exception
    {
        SurveyBuffer buffer = new SurveyBuffer(1000);
        Path file = mFolder.resolve("baseband").resolve("a.wav");
        byte[] data = new byte[800];
        new Random(1).nextBytes(data);
        buffer.add(file, new SurveyBuffer.Samples(data, 50_000));
        assertTrue(buffer.hasRoom(200));
        assertFalse(buffer.hasRoom(201));
        buffer.save(file);
        assertEquals(0, buffer.getBytes());

        try(AudioInputStream audio = AudioSystem.getAudioInputStream(file.toFile()))
        {
            assertEquals(50_000, audio.getFormat().getSampleRate());
            assertArrayEquals(data, audio.readAllBytes());
        }

        buffer.add(file, new SurveyBuffer.Samples(data, 50_000));
        assertEquals(1, buffer.clear().size());
        assertEquals(0, buffer.getBytes());
    }

    /**
     * Tuner that receives noise, an FM signal and an unmodulated carrier
     */
    private static RetuningTuner tuner() throws Exception
    {
        Random random = new Random(1);
        float[] noise = new float[1 << 20];

        for(int x = 0; x < noise.length; x++)
        {
            noise[x] = (float)(random.nextGaussian() * 0.002);
        }

        return new RetuningTuner(RATE, LOW, (center, position, samples) -> {
            for(int x = 0; x < samples.length / 2; x++)
            {
                double time = (double)(position + x) / RATE;
                double signal = 2.0 * Math.PI * ((double)(SIGNAL - center) / RATE * (position + x) % 1.0) +
                    2.5 * Math.sin(2.0 * Math.PI * 1000 * time);
                double carrier = 2.0 * Math.PI * ((double)(CARRIER - center) / RATE * (position + x) % 1.0);
                samples[2 * x] = noise[(int)((2 * position + 2 * x) % noise.length)] +
                    (float)(0.05 * Math.cos(signal) + 0.05 * Math.cos(carrier));
                samples[2 * x + 1] = noise[(int)((2 * position + 2 * x + 1) % noise.length)] +
                    (float)(0.05 * Math.sin(signal) + 0.05 * Math.sin(carrier));
            }
        });
    }

    private static void await(String message, BooleanSupplier condition) throws Exception
    {
        long deadline = System.currentTimeMillis() + 40_000;

        while(!condition.getAsBoolean())
        {
            assertTrue(System.currentTimeMillis() < deadline, message);
            Thread.sleep(20);
        }
    }

    private SurveyModel model(boolean keep) throws Exception
    {
        SurveyConfiguration configuration = new SurveyConfiguration();
        configuration.setRanges(List.of(new SurveyConfiguration.FrequencyRange(LOW, LOW + 500_000)));
        configuration.setAutoGain(false);
        configuration.setAnalysisSeconds(2);
        configuration.setKeepIdentifiedBaseband(keep);
        configuration.setKeepUnknownBaseband(keep);
        return SurveyModel.create(mFolder.resolve("survey"), configuration);
    }

    private static SurveyEntry entry(SurveyModel model, long frequency)
    {
        Integer id = model.findEntry(frequency);
        return id != null ? model.getEntry(id) : null;
    }

    @Test
    void overloadDiscardsEverythingAndTheSurveyComesBack() throws Exception
    {
        AtomicReference<Load> load = new AtomicReference<>(IDLE);
        RetuningTuner tuner = tuner();
        SurveyModel model = model(false);
        SurveyEngine engine = new SurveyEngine(tuner, model);
        engine.setGuard(new SurveyResourceGuard(load::get, 1), 3_000, 500);

        try
        {
            tuner.start();
            engine.start();
            await("captured", () -> tuner.getChannelSourceManager().getTunerChannelCount() > 0);

            //Busy: the capture in progress goes on, and waits in memory
            load.set(cpu(0.5));
            await("waits in memory", () -> engine.getBuffer().getBytes() > 0);
            Thread.sleep(1_500);
            assertTrue(engine.getBuffer().getBytes() > 0, "Not decoded while the computer is busy");
            assertEquals(0, entry(model, SIGNAL).getAnalyses());
            assertFalse(Files.exists(mFolder.resolve("survey").resolve("baseband")), "Nothing on disk");

            //Overloaded
            load.set(cpu(0.95));
            await("paused", () -> engine.getPauseReason() != null);
            assertEquals(0, engine.getBuffer().getBytes());
            assertEquals(0, tuner.getChannelSourceManager().getTunerChannelCount());
            assertFalse(tuner.getTunerController().hasBufferListeners(), "The tuner's samples aren't processed");
            assertTrue(entry(model, SIGNAL).getRecordings().isEmpty());
            assertTrue(tuner.isReserved(), "The survey keeps its tuner");
            Thread.sleep(4_000);
            assertNotNull(engine.getPauseReason(), "Still busy after the pause");

            load.set(IDLE);
            await("resumed", () -> engine.getPauseReason() == null);
            await("analyzed", () -> entry(model, SIGNAL).getAnalyses() + entry(model, SIGNAL).getMissedAnalyses() > 0);
            assertNotNull(entry(model, CARRIER), "The carrier is on record");
            assertEquals(0, SurveyEngine.getAttempts(entry(model, CARRIER)), "but isn't decoded: " +
                entry(model, CARRIER).getBandwidth() + " Hz wide");
            await("released", () -> engine.getBuffer().getBytes() == 0 ||
                SurveyEngine.getAttempts(entry(model, SIGNAL)) < 3);
        }
        finally
        {
            engine.stopAndWait(10_000);
            tuner.stop();
        }

        assertFalse(tuner.isReserved());
        assertNull(engine.getPauseReason());
    }

    /**
     * Test: a survey that can't start says why, and is over
     */
    @Test
    void busyTunerIsReported() throws Exception
    {
        RetuningTuner tuner = tuner();
        assertTrue(tuner.reserve("Something else"));
        SurveyModel model = model(false);
        SurveyEngine engine = new SurveyEngine(tuner, model);
        AtomicReference<SurveyEngine> ended = new AtomicReference<>();
        engine.addCompletionListener(ended::set);
        engine.start();
        await("ended", () -> !engine.isRunning());
        assertEquals(engine, ended.get(), "The survey manager is told");
        assertEquals(SurveyResults.State.ERROR, model.getResults().getState());
        assertTrue(model.getResults().getStateMessage().contains("Something else"), model.getResults().getStateMessage());
    }

    /**
     * Test: a tuner that disconnects ends its survey, so that another can start when the tuner is back
     */
    @Test
    void disconnectedTunerEndsTheSurvey() throws Exception
    {
        RetuningTuner tuner = tuner();
        SurveyModel model = model(false);
        SurveyEngine engine = new SurveyEngine(tuner, model);
        engine.setGuard(new SurveyResourceGuard(() -> IDLE, 1), 3_000, 500);
        tuner.start();
        engine.start();
        await("captured", () -> tuner.getChannelSourceManager().getTunerChannelCount() > 0);
        tuner.stop();
        await("ended", () -> !engine.isRunning());
        assertEquals(SurveyResults.State.ERROR, model.getResults().getState());
        assertTrue(model.getResults().getStateMessage().contains("disconnected"), model.getResults().getStateMessage());
    }

    @Test
    void runningAnalysesWaitWhileTheComputerIsBusy() throws Exception
    {
        SurveyResourceGuard guard = guard(IDLE, IDLE, IDLE);
        guard.throttle(() -> false);
        guard.update(cpu(0.55));
        Thread worker = new Thread(() -> guard.throttle(() -> false));
        worker.start();
        worker.join(500);
        assertTrue(worker.isAlive(), "Waits");
        guard.update(cpu(0.2));
        worker.join(5_000);
        assertFalse(worker.isAlive(), "Goes on");
        guard.update(cpu(0.55));
        guard.throttle(() -> true);
    }

    @Test
    void keptSignalsAreWrittenToDisk() throws Exception
    {
        RetuningTuner tuner = tuner();
        SurveyModel model = model(true);
        SurveyEngine engine = new SurveyEngine(tuner, model);
        engine.setGuard(new SurveyResourceGuard(() -> IDLE, 1), 3_000, 500);

        try
        {
            tuner.start();
            engine.start();
            await("analyzed", () -> entry(model, SIGNAL) != null && entry(model, SIGNAL).getAnalyses() > 0);
        }
        finally
        {
            engine.stopAndWait(10_000);
            tuner.stop();
        }

        List<SurveyRecording> recordings = entry(model, SIGNAL).getRecordings();
        assertFalse(recordings.isEmpty());

        for(SurveyRecording recording: recordings)
        {
            assertTrue(Files.size(model.getFolder().resolve(recording.path())) > 1000);
        }
    }

    /**
     * What is worth decoding: a radio channel's width, clearly above the noise
     */
    @Test
    void onlyPlausibleSignalsAreDecoded()
    {
        assertTrue(decodable(20, 9_000));
        assertTrue(decodable(20, 25_000));
        assertFalse(decodable(10, 9_000), "Barely above the noise");
        assertTrue(decodable(20, 7_000), "Narrow analog voice");
        assertFalse(decodable(40, 6_100), "A carrier or interference");
        assertFalse(decodable(40, 60_000), "Wideband");
    }

    private static boolean decodable(double snr, double bandwidth)
    {
        return SurveyEngine.isDecodable(new BandActivityDetector.DetectedSignal(SIGNAL, bandwidth, snr, snr - 3, 1.0,
            0, 1000), 6.0, 1220);
    }
}
