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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;

/**
 * Settings of the signal log.  Off by default.
 *
 * @param enabled to survey with the tuner whenever the application runs
 * @param tuner preferred name of the tuner, which the signal log takes for itself
 * @param ranges of frequencies to survey
 * @param sessionHours that each survey runs before a new one starts.  A survey stops analyzing a signal once it has
 * identified it, so a new survey is what finds another user of the same frequency.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SignalLogConfiguration(boolean enabled, String tuner, List<SignalRange> ranges, int sessionHours)
{
    private static final ObjectMapper MAPPER = new ObjectMapper();
    public static final int DEFAULT_SESSION_HOURS = 6;
    public static final int MAX_SESSION_HOURS = 24;
    public static final int MAX_RANGES = 20;

    /**
     * VHF public safety band
     */
    public static final SignalRange DEFAULT_RANGE = new SignalRange(150_000_000L, 162_000_000L);

    /**
     * Frequency range in Hertz
     */
    public record SignalRange(long minimum, long maximum)
    {
    }

    public SignalLogConfiguration
    {
        tuner = tuner == null || tuner.isBlank() ? null : tuner.trim();
        ranges = ranges == null || ranges.isEmpty() ? List.of(DEFAULT_RANGE) : List.copyOf(ranges);
        sessionHours = sessionHours <= 0 ? DEFAULT_SESSION_HOURS : Math.min(sessionHours, MAX_SESSION_HOURS);
    }

    public static SignalLogConfiguration defaults()
    {
        return new SignalLogConfiguration(false, null, null, 0);
    }

    /**
     * Checks the settings.
     * @return what is wrong with them, or null
     */
    public String check()
    {
        if(enabled && tuner == null)
        {
            return "Choose a tuner";
        }

        if(ranges.size() > MAX_RANGES)
        {
            return "Use " + MAX_RANGES + " frequency ranges or fewer";
        }

        for(SignalRange range: ranges)
        {
            if(range.minimum() <= 0 || range.maximum() <= range.minimum())
            {
                return "Each frequency range needs a start below its end";
            }
        }

        return null;
    }

    public String toJson()
    {
        try
        {
            return MAPPER.writeValueAsString(this);
        }
        catch(JsonProcessingException e)
        {
            throw new IllegalStateException("Unable to write the signal log settings", e);
        }
    }

    /**
     * Settings from JSON, or the defaults when it is null or can't be read
     */
    public static SignalLogConfiguration fromJson(String json)
    {
        if(json != null && !json.isBlank())
        {
            try
            {
                return MAPPER.readValue(json, SignalLogConfiguration.class);
            }
            catch(JsonProcessingException e)
            {
                //Use the defaults
            }
        }

        return defaults();
    }
}
