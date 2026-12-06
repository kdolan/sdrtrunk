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

package io.github.dsheirer.module.decode.p25.phase1;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.dsheirer.sample.complex.ComplexSamples;
import io.github.dsheirer.source.SourceEvent;
import java.io.File;
import org.junit.jupiter.api.Test;

/**
 * The live processing chain configures the decoder through a sample rate source event, not setSampleRate().  Every
 * diversity track must be configured by that path (an override of only the one-argument setSampleRate() left the
 * tracks unconfigured after upstream #2832, and each sample buffer threw a NullPointerException).
 */
public class P25P1DecoderC4FMDiversitySourceEventTest
{
    private static final String CLIP = "testdata/baseband/p25-c4fm-f/p25-c4fm-f_01_100000007_baseband.wav";

    @Test
    public void sampleRateSourceEventConfiguresEveryTrack() throws Exception
    {
        File file = new File(CLIP);
        assumeTrue(file.exists(), "corpus clip not present: " + file);

        for(boolean channelFiltered: new boolean[]{false, true})
        {
            P25P1DecoderC4FMDiversity decoder = new P25P1DecoderC4FMDiversity();
            int[] messages = {0};
            decoder.setMessageListener(message -> messages[0]++);
            decoder.start();

            try(TestComplexWaveSource source = new TestComplexWaveSource(file))
            {
                decoder.getSourceEventListener().receive(SourceEvent.sampleRateChange(source.getSampleRate(),
                    channelFiltered, "test"));
                source.setListener(buffer -> {
                    var iterator = buffer.iterator();
                    while(iterator.hasNext())
                    {
                        ComplexSamples samples = iterator.next();
                        assertDoesNotThrow(() -> decoder.receive(samples));
                    }
                });

                //A strong clip, so the primary decodes and the secondary tracks run
                for(int n = 0; n < 400 && source.next(2048); n++)
                {
                }
            }

            decoder.stop();
            assertTrue(messages[0] > 0, "decodes after configuration by source event");
        }
    }
}
