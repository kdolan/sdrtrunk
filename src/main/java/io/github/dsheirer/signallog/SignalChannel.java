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
import io.github.dsheirer.module.decode.config.DecodeConfiguration;
import io.github.dsheirer.module.decode.nbfm.DecodeConfigNBFM;
import io.github.dsheirer.module.decode.p25.phase1.DecodeConfigP25Phase1;
import io.github.dsheirer.module.decode.squelch.SquelchDecoderConfig;
import io.github.dsheirer.module.decode.squelch.ctcss.CTCSSCode;
import io.github.dsheirer.module.survey.SurveyEntry;
import io.github.dsheirer.module.survey.SurveyPlaylist;
import io.github.dsheirer.record.RecorderType;

/**
 * Playlist channel for a user of a logged signal's frequency, set up from what the signal log found out about it.
 *
 * @param channel that decodes the user, with its calls recorded.  It isn't in the playlist yet.
 * @param filter that keeps other users of the frequency out, e.g. a tone, or null when the channel has none
 */
public record SignalChannel(Channel channel, String filter)
{
    /**
     * System name of the channels, to find them in the playlist
     */
    public static final String SYSTEM = "Signals";
    //Channel frequencies are multiples of this, and a signal can be measured a little off its channel
    private static final long STEP_BELOW_300_MHZ = 2_500;
    private static final long STEP = 6_250;

    /**
     * Creates a channel.
     * @param signal in the log
     * @param identity of the user to decode
     * @param frequency of the signal's channel in Hertz: the listed one, or the measured one
     * @return channel, or null when there's no decoder for the user's protocol
     */
    public static SignalChannel create(LoggedSignal signal, SignalIdentity identity, long frequency)
    {
        SurveyEntry entry = identity.toSurveyEntry(getChannelFrequency(frequency));
        entry.setBandwidth(signal.bandwidth());

        if(!SurveyPlaylist.hasDecoder(entry))
        {
            return null;
        }

        Channel channel = SurveyPlaylist.createChannel(entry, SYSTEM);
        channel.getRecordConfiguration().addRecorder(RecorderType.AUDIO);
        return new SignalChannel(channel, setFilter(channel.getDecodeConfiguration(), identity.code()));
    }

    /**
     * Nearest frequency that a channel can have
     */
    static long getChannelFrequency(long frequency)
    {
        long step = frequency < 300_000_000 ? STEP_BELOW_300_MHZ : STEP;
        return Math.round((double)frequency / step) * step;
    }

    /**
     * Sets the decoder up for the user's code
     * @return filter that is set, or null
     */
    private static String setFilter(DecodeConfiguration decode, String code)
    {
        if(code == null)
        {
            return null;
        }

        String value = code.substring(code.indexOf(' ') + 1);

        if(decode instanceof DecodeConfigNBFM fm)
        {
            SquelchDecoderConfig squelch = null;

            if(code.startsWith("CTCSS "))
            {
                squelch = new SquelchDecoderConfig(SquelchDecoderConfig.SquelchType.CTCSS,
                    CTCSSCode.fromFrequency(Float.parseFloat(value)).name());
            }
            else if(code.startsWith("DCS "))
            {
                squelch = new SquelchDecoderConfig(SquelchDecoderConfig.SquelchType.DCS, "N" + value);
            }

            if(squelch != null && squelch.isValid())
            {
                fm.addSquelchDecoder(squelch);
                return code;
            }
        }
        else if(decode instanceof DecodeConfigP25Phase1 p25 && code.startsWith("NAC "))
        {
            //Helps the decoder with weak signals.  It still decodes others.
            p25.setConfiguredNAC(Integer.parseInt(value, 16));
        }

        return null;
    }
}
