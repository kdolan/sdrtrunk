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

import io.github.dsheirer.signallog.LoggedSignal;
import io.github.dsheirer.signallog.SignalLogConfiguration;
import io.github.dsheirer.signallog.SignalLogService;
import io.github.dsheirer.settings.Setting;
import io.github.dsheirer.source.tuner.Tuner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the signal log on a simulated tuner.  In this package for the survey tests' tuner.
 */
class SignalLogServiceTest
{
    private static final int RATE = 1_000_000;
    private static final long LOW = 155_000_000L;
    private static final long CARRIER = LOW + 250_000;

    @TempDir
    Path mFolder;

    @BeforeEach
    @AfterEach
    void clearSettings()
    {
        Setting.SIGNAL_LOG_CONFIGURATION.remove();
        //Not this computer's load
        SurveyResourceGuard.sTestLoad = () -> SurveyResourceTest.IDLE;
    }

    @AfterAll
    static void clearLoad()
    {
        SurveyResourceGuard.sTestLoad = null;
    }

    /**
     * Tuner that receives noise and one FM signal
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
            double offset = (double)(CARRIER - center) / RATE;

            for(int x = 0; x < samples.length / 2; x++)
            {
                double time = (double)(position + x) / RATE;
                double angle = 2.0 * Math.PI * (offset * (position + x) % 1.0) +
                    2.0 * Math.sin(2.0 * Math.PI * 1000 * time);
                samples[2 * x] = noise[(int)((2 * position + 2 * x) % noise.length)] +
                    (float)(0.05 * Math.cos(angle));
                samples[2 * x + 1] = noise[(int)((2 * position + 2 * x + 1) % noise.length)] +
                    (float)(0.05 * Math.sin(angle));
            }
        });
    }

    private static SignalLogConfiguration enabled(String tuner)
    {
        return new SignalLogConfiguration(true, tuner, List.of(new SignalLogConfiguration.SignalRange(LOW,
            LOW + 500_000)), 6);
    }

    private long surveyFolders() throws Exception
    {
        Path folder = mFolder.resolve("surveys").resolve("signal-log");

        if(!Files.isDirectory(folder))
        {
            return 0;
        }

        try(Stream<Path> folders = Files.list(folder))
        {
            return folders.count();
        }
    }

    @Test
    void takesItsTunerRecordsWhatItHearsAndLetsGo() throws Exception
    {
        RetuningTuner tuner = tuner();
        Path surveys = mFolder.resolve("surveys").resolve("signal-log");

        for(String old: List.of("20260101_000000", "20260102_000000", "20260103_000000", "20260104_000000"))
        {
            Files.createDirectories(surveys.resolve(old).resolve("baseband"));
        }

        Files.createDirectories(surveys.resolve("mine"));
        SignalLogService service = new SignalLogService(() -> List.of(tuner), null, null, mFolder.resolve("db"),
            mFolder.resolve("surveys"));

        try
        {
            tuner.start();
            service.start();
            assertEquals(SignalLogService.State.OFF, service.getStatus().state(), "off until it's turned on");
            assertFalse(tuner.isReserved());

            service.configure(enabled(tuner.getPreferredName()));
            service.awaitTuner(10_000);
            assertTrue(tuner.isReserved(), service.getStatus().toString());
            assertEquals(SignalLogService.State.RUNNING, service.getStatus().state());
            assertEquals(4, surveyFolders(), "the last two old surveys, the new one, and a folder that isn't a survey");
            //The wait for a low load, and one dwell of 30 seconds
            Thread.sleep(50_000);
            service.stop();

            assertFalse(tuner.isReserved(), "the tuner is free again");
            assertEquals(SignalLogService.State.OFF, service.getStatus().state());
            List<LoggedSignal> signals = service.getStore().list();
            LoggedSignal signal = signals.stream().filter(heard -> Math.abs(heard.frequency() - CARRIER) < 2_500)
                .findFirst().orElseThrow(() -> new AssertionError("The signal isn't in the log: " + signals));
            assertTrue(signal.activeMillis() > 5_000, signal.toString());

            //Turned on again, as after a restart, it adds to the same signal
            service.start();
            service.awaitTuner(10_000);
            assertTrue(tuner.isReserved());
        }
        finally
        {
            service.dispose();
            tuner.stop();
        }

        assertFalse(tuner.isReserved());
    }

    @Test
    void waitsForItsTunerAndNeverUsesAnother() throws Exception
    {
        RetuningTuner other = tuner();
        List<Tuner> tuners = new CopyOnWriteArrayList<>(List.of(other));
        SignalLogService service = new SignalLogService(() -> tuners, null, null, mFolder.resolve("db"),
            mFolder.resolve("surveys"));

        try
        {
            assertThrows(IllegalArgumentException.class, () -> service.configure(enabled(null)));
            service.configure(enabled("RSPdx"));
            service.awaitTuner(5_000);
            assertEquals(SignalLogService.State.WAITING, service.getStatus().state());
            assertTrue(service.getStatus().message().contains("RSPdx"), service.getStatus().message());
            assertFalse(other.isReserved());

            //In use by something else
            assertTrue(other.reserve("Test"));
            service.configure(enabled(other.getPreferredName()));
            service.awaitTuner(5_000);
            assertEquals(SignalLogService.State.WAITING, service.getStatus().state());
            assertEquals("Test", other.getReservation());
        }
        finally
        {
            service.dispose();
        }
    }
}
