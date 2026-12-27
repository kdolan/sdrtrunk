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

import java.util.List;

/**
 * One frequency in the signal log, with everything heard on it.
 *
 * @param id in the signal log database
 * @param frequency in Hertz
 * @param bandwidth occupied, in Hertz
 * @param firstSeen in milliseconds since the epoch
 * @param lastSeen in milliseconds since the epoch
 * @param observations count of survey dwells that heard it
 * @param activeMillis time that it was on the air while the survey listened
 * @param observedMillis time that the survey listened on its frequency, since it was first heard
 * @param peakSnrDb strongest signal to noise ratio, or null
 * @param sessions count of surveys that heard it
 * @param label the user's name for it, or null
 * @param notes the user's notes, or null
 * @param ignored true when the user hid it, e.g. interference
 * @param identities of the transmitters heard on the frequency, most recent first
 */
public record LoggedSignal(long id, long frequency, double bandwidth, long firstSeen, long lastSeen, long observations,
                           long activeMillis, long observedMillis, Double peakSnrDb, int sessions, String label,
                           String notes, boolean ignored, List<SignalIdentity> identities)
{
    /**
     * Heard this many times, a detection counts as a signal rather than a possible noise burst
     */
    public static final int CONFIRMED_OBSERVATIONS = 3;

    public LoggedSignal
    {
        identities = identities == null ? List.of() : List.copyOf(identities);
    }

    /**
     * Indicates that this is a signal: it was identified, or heard more than once or twice
     */
    public boolean isConfirmed()
    {
        return observations >= CONFIRMED_OBSERVATIONS || !identities.isEmpty();
    }
}
