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

package io.github.dsheirer.module.decode.mdc1200;

import io.github.dsheirer.message.IMessage;
import java.util.Random;

/**
 * Measures how often the MDC-1200 decoder accepts a CRC-valid message from noise: feeds hours of FM discriminator
 * noise (no carrier) at 8 kHz and counts sync detections and valid messages.  A pre-squelch feed runs the decoder on
 * the noise between transmissions, so this rate times the channel's idle hours is the expected false decode count.
 * Usage: MDCNoiseFalseAcceptProbe [hours] [syncThreshold]
 */
public class MDCNoiseFalseAcceptProbe
{
    public static void main(String[] args)
    {
        double hours = args.length > 0 ? Double.parseDouble(args[0]) : 1.0;
        int threshold = args.length > 1 ? Integer.parseInt(args[1]) : 8;
        long total = (long)(hours * 3600 * 8000);

        MDCDecoder decoder = new MDCDecoder(threshold);
        long[] valid = {0};
        long[] invalid = {0};
        decoder.setMessageListener((IMessage message) -> {
            if(message.isValid())
            {
                valid[0]++;
                System.out.println("  VALID from noise: " + message);
            }
            else
            {
                invalid[0]++;
            }
        });

        //FM discriminator output for noise only: phase differences of complex Gaussian noise, uniform-ish over
        //+/- pi, then low pass filtered by the channel.  A 3-tap moving average approximates the audio band limit.
        Random random = new Random(1);
        float[] buffer = new float[4096];
        double prevI = 1, prevQ = 0;
        float a = 0, b = 0;
        long start = System.currentTimeMillis();

        for(long done = 0; done < total; done += buffer.length)
        {
            for(int x = 0; x < buffer.length; x++)
            {
                double i = random.nextGaussian();
                double q = random.nextGaussian();
                float phase = (float)Math.atan2(q * prevI - i * prevQ, i * prevI + q * prevQ);
                prevI = i;
                prevQ = q;
                buffer[x] = (phase + a + b) / 3.0f * 0.3f;
                b = a;
                a = phase;
            }

            decoder.receive(buffer);
        }

        System.out.printf("%.1f h of noise, sync threshold %d: %d CRC-valid (false) messages, %d CRC-fail, %.0f s%n",
            hours, threshold, valid[0], invalid[0], (System.currentTimeMillis() - start) / 1000.0);
    }
}
