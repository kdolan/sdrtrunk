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

import io.github.dsheirer.alias.AliasModel;
import io.github.dsheirer.controller.channel.Channel;
import io.github.dsheirer.controller.channel.ChannelProcessingManager;
import io.github.dsheirer.controller.channel.map.ChannelMapModel;
import io.github.dsheirer.eventbus.MyEventBus;
import io.github.dsheirer.module.decode.nbfm.DecodeConfigNBFM;
import io.github.dsheirer.module.survey.RetuningTuner;
import io.github.dsheirer.settings.Settings;
import io.github.dsheirer.source.Source;
import io.github.dsheirer.source.SourceException;
import io.github.dsheirer.source.config.SourceConfigTuner;
import io.github.dsheirer.source.tuner.TunerClass;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import javafx.application.Platform;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A tuner that hangs without an error loses its channels to the other tuners, and gets back to work when it can
 */
class TunerWatchdogTest
{
    private static final int RATE = 1_000_000;

    private static class TestTuner extends DiscoveredTuner
    {
        private final String mName;
        private final long mFrequency;
        private boolean mBroken;

        private TestTuner(String name, long frequency)
        {
            mName = name;
            mFrequency = frequency;
        }

        @Override
        public TunerClass getTunerClass()
        {
            return TunerClass.TEST_TUNER;
        }

        @Override
        public String getId()
        {
            return mName;
        }

        @Override
        public void start()
        {
            if(isAvailable() && !hasTuner())
            {
                if(mBroken)
                {
                    setErrorMessage("Can't open the device");
                    return;
                }

                try
                {
                    mTuner = new RetuningTuner(RATE, mFrequency, (center, position, samples) -> {});
                    mTuner.start();
                }
                catch(SourceException e)
                {
                    throw new IllegalStateException(e);
                }
            }
        }
    }

    @BeforeAll
    static void startToolkit()
    {
        try
        {
            Platform.startup(() -> {});
        }
        catch(IllegalStateException e)
        {
            //Another test started it
        }
    }

    private static Channel channel(String name, long frequency)
    {
        Channel channel = new Channel(name);
        channel.setDecodeConfiguration(new DecodeConfigNBFM());
        SourceConfigTuner source = new SourceConfigTuner();
        source.setFrequency(frequency);
        channel.setSourceConfiguration(source);
        return channel;
    }

    private static Set<String> names(List<Channel> channels)
    {
        return channels.stream().map(Channel::getName).collect(Collectors.toSet());
    }

    private static void await(String message, BooleanSupplier condition) throws Exception
    {
        long deadline = System.currentTimeMillis() + 30_000;

        while(!condition.getAsBoolean())
        {
            assertTrue(System.currentTimeMillis() < deadline, message);
            Thread.sleep(20);
        }
    }

    @Test
    void channelsMoveAndComeBack() throws Exception
    {
        TestTuner first = new TestTuner("First", 155_000_000);
        TestTuner second = new TestTuner("Second", 160_000_000);
        List<DiscoveredTuner> tuners = new ArrayList<>(List.of(first, second));
        ChannelProcessingManager manager = new ChannelProcessingManager(new ChannelMapModel(), null,
            (config, specification, thread) -> {
                for(DiscoveredTuner tuner: tuners)
                {
                    if(tuner.isAvailable() && tuner.hasTuner())
                    {
                        Source source = tuner.getTuner().getChannelSourceManager().getSource(
                            ((SourceConfigTuner)config).getTunerChannel(specification.getBandwidth()), specification,
                            thread);

                        if(source != null)
                        {
                            return source;
                        }
                    }
                }

                return null;
            }, new AliasModel(), new Settings());
        TunerWatchdog watchdog = new TunerWatchdog(() -> tuners, tuner -> true, MyEventBus.getGlobalEventBus()::post);
        MyEventBus.getGlobalEventBus().register(manager);

        try
        {
            for(DiscoveredTuner tuner: tuners)
            {
                tuner.addTunerStatusListener((discovered, previous, current) ->
                    watchdog.statusChanged(discovered, current));
                tuner.start();
            }

            manager.start(channel("A", 155_100_000));
            manager.start(channel("B", 155_200_000));
            manager.start(channel("C", 160_100_000));
            assertEquals(2, first.getTuner().getChannelSourceManager().getTunerChannelCount());
            assertEquals(1, second.getTuner().getChannelSourceManager().getTunerChannelCount());

            Thread.sleep(1_500);
            watchdog.check(1_000);
            assertTrue(first.hasTuner() && second.hasTuner(), "Both deliver samples");

            ((RetuningTuner)first.getTuner()).hang();
            Thread.sleep(1_500);
            first.mBroken = true;
            watchdog.check(1_000);
            assertFalse(first.hasTuner(), "Out of use at once");

            //Two channels are worth more than the one that the other tuner has
            await("moved", () -> names(manager.getProcessingChannels()).equals(Set.of("A", "B")) &&
                second.getTuner().getChannelSourceManager().getTunerChannelCount() == 2);
            assertEquals(TunerStatus.ERROR, first.getTunerStatus());

            watchdog.restart(first);
            assertEquals(TunerStatus.ERROR, first.getTunerStatus(), "Still broken");
            Thread.sleep(500);
            assertEquals(Set.of("A", "B"), names(manager.getProcessingChannels()));

            first.mBroken = false;
            watchdog.restart(first);
            await("came back", () -> names(manager.getProcessingChannels()).equals(Set.of("A", "B", "C")));
            assertEquals(1, first.getTuner().getChannelSourceManager().getTunerChannelCount());
        }
        finally
        {
            MyEventBus.getGlobalEventBus().unregister(manager);
            manager.shutdown();
            first.stop();
            second.stop();
        }
    }

    @Test
    void unusedTunerIsLeftAlone() throws Exception
    {
        TestTuner tuner = new TestTuner("Unused", 155_000_000);
        TunerWatchdog watchdog = new TunerWatchdog(() -> List.of(tuner), watched -> true, event -> {});
        tuner.start();
        ((RetuningTuner)tuner.getTuner()).hang();
        Thread.sleep(300);
        watchdog.check(100);
        assertTrue(tuner.hasTuner());
        tuner.stop();
    }

    @Test
    void retriesSlowDown()
    {
        assertEquals(1, TunerWatchdog.getRetryMinutes(1));
        assertEquals(2, TunerWatchdog.getRetryMinutes(2));
        assertEquals(16, TunerWatchdog.getRetryMinutes(5));
        assertEquals(30, TunerWatchdog.getRetryMinutes(6));
        assertEquals(30, TunerWatchdog.getRetryMinutes(500));
    }
}
