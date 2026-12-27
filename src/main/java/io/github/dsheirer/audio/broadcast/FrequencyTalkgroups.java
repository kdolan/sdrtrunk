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

package io.github.dsheirer.audio.broadcast;

import io.github.dsheirer.identifier.Form;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.identifier.IdentifierClass;
import io.github.dsheirer.identifier.Role;
import io.github.dsheirer.identifier.configuration.ConfigurationLongIdentifier;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Talkgroup that one stream uploads each channel frequency as, for services that number conventional channels their own
 * way, e.g. the slot numbers of a Broadcastify Calls node.  Unlike the 'Stream As Talkgroup' alias setting, which every
 * stream shares, each stream has its own list.
 *
 * Text format: MHz=talkgroup pairs separated by commas, semicolons or new lines, e.g. "153.995=1, 154.175=2".
 *
 * A stream with a list uploads only the listed frequencies.  Conventional channels mostly decode as talkgroup 1, so an
 * unlisted channel would otherwise be uploaded as whichever channel the service numbers 1.
 */
public class FrequencyTalkgroups
{
    private static final int HERTZ_PER_MHZ_DIGITS = 6;
    private final Map<Long,Integer> mTalkgroups;

    private FrequencyTalkgroups(Map<Long,Integer> talkgroups)
    {
        mTalkgroups = talkgroups;
    }

    /**
     * Parses the list.
     * @param text to parse, may be null or empty
     * @throws IllegalArgumentException with a message for the user when an entry isn't valid or a frequency is repeated
     */
    public static FrequencyTalkgroups parse(String text)
    {
        Map<Long,Integer> talkgroups = new LinkedHashMap<>();

        if(text != null)
        {
            for(String entry: text.split("[,;\\r\\n]+"))
            {
                if(!entry.isBlank())
                {
                    String[] parts = entry.split("=", -1);

                    if(parts.length != 2)
                    {
                        throw new IllegalArgumentException("'" + entry.trim() + "' isn't in the form 153.995=1");
                    }

                    long frequency = parseFrequency(parts[0].trim());

                    if(talkgroups.putIfAbsent(frequency, parseTalkgroup(parts[1].trim())) != null)
                    {
                        throw new IllegalArgumentException("Frequency " + parts[0].trim() + " is listed more than once");
                    }
                }
            }
        }

        return new FrequencyTalkgroups(talkgroups);
    }

    private static long parseFrequency(String text)
    {
        try
        {
            long frequency = new BigDecimal(text).movePointRight(HERTZ_PER_MHZ_DIGITS).longValueExact();

            //A larger value was probably entered in Hertz
            if(frequency > 0 && frequency < 10_000_000_000L)
            {
                return frequency;
            }
        }
        catch(ArithmeticException | NumberFormatException e)
        {
            //Reported below
        }

        throw new IllegalArgumentException("'" + text + "' isn't a frequency in MHz");
    }

    private static int parseTalkgroup(String text)
    {
        try
        {
            int talkgroup = Integer.parseInt(text);

            if(talkgroup > 0)
            {
                return talkgroup;
            }
        }
        catch(NumberFormatException nfe)
        {
            //Reported below
        }

        throw new IllegalArgumentException("'" + text + "' isn't a talkgroup number");
    }

    /**
     * Talkgroup to upload the recording as, or null when its channel frequency isn't listed.
     */
    public Integer getTalkgroup(AudioRecording audioRecording)
    {
        Identifier identifier = audioRecording.getIdentifierCollection().getIdentifier(IdentifierClass.CONFIGURATION,
            Form.CHANNEL_FREQUENCY, Role.ANY);
        return identifier instanceof ConfigurationLongIdentifier frequency ? mTalkgroups.get(frequency.getValue()) : null;
    }

    /**
     * Applies a stream's list to a recording that is about to be uploaded.
     * @param text of the stream's list, may be null or empty
     * @param audioRecording to upload
     * @return the reason not to upload the recording, or null to upload it
     */
    public static String getSuppressedReason(String text, AudioRecording audioRecording)
    {
        if(text == null || text.isBlank())
        {
            return null;
        }

        try
        {
            return parse(text).getTalkgroup(audioRecording) != null ? null :
                "The channel frequency isn't in Talkgroups by Frequency (stream settings)";
        }
        catch(IllegalArgumentException iae)
        {
            return "Talkgroups by Frequency isn't valid (stream settings): " + iae.getMessage();
        }
    }

    /**
     * Talkgroup from a stream's list for the recording.
     * @param text of the stream's list, may be null or empty
     * @return talkgroup, or null when the stream has no valid list or the frequency isn't listed
     */
    public static Integer getTalkgroup(String text, AudioRecording audioRecording)
    {
        if(text == null || text.isBlank())
        {
            return null;
        }

        try
        {
            return parse(text).getTalkgroup(audioRecording);
        }
        catch(IllegalArgumentException iae)
        {
            return null;
        }
    }
}
