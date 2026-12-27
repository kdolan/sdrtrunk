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

import io.github.dsheirer.module.survey.SurveyEntry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One user of a frequency: a protocol with the code that sets it apart from other users of the same frequency, such as
 * a P25 NAC, a DMR color code or a CTCSS tone.
 *
 * @param key that tells users of the same frequency apart, see {@link #of(SurveyEntry)}
 * @param code of the user, e.g. NAC 33B, or null when none was found
 * @param protocol that the survey identified
 * @param channelType e.g. Control or Voice, or null
 * @param vendors or null
 * @param confidence of the identification, 0.0 to 1.0
 * @param details that the protocol carries, by name
 * @param signaling squelch and in-band signaling
 * @param firstSeen in milliseconds since the epoch
 * @param lastSeen in milliseconds since the epoch
 * @param times that the user was identified
 */
public record SignalIdentity(String key, String code, String protocol, String channelType, String vendors,
                             double confidence, Map<String,String> details, List<String> signaling, long firstSeen,
                             long lastSeen, int times)
{
    /**
     * Details that tell the users of a frequency apart: the first one found is used
     */
    private static final List<String> CODES = List.of("NAC", "DCC", "Color Code", "RAN");
    private static final Pattern CTCSS = Pattern.compile("CTCSS.*?(\\d+(?:\\.\\d+)?)\\s*Hz");
    private static final Pattern DCS = Pattern.compile("DCS-(\\d{3})");
    private static final Pattern HEX_PART = Pattern.compile("x([0-9A-Fa-f]+)");

    public SignalIdentity
    {
        details = details == null ? Map.of() : new LinkedHashMap<>(details);
        signaling = signaling == null ? List.of() : List.copyOf(signaling);
    }

    /**
     * Identity of a surveyed signal.
     * @return identity, or null when the survey hasn't identified the signal
     */
    public static SignalIdentity of(SurveyEntry entry)
    {
        if(entry.getStatus() != SurveyEntry.Status.IDENTIFIED || entry.getProtocol() == null)
        {
            return null;
        }

        String code = getCode(entry);
        String family = getFamily(entry.getProtocol());
        return new SignalIdentity(code != null ? family + "|" + code : family, code, entry.getProtocol(),
            entry.getChannelType(), entry.getVendors(), entry.getConfidence(), entry.getDetails(), entry.getSignaling(),
            entry.getFirstSeen(), entry.getLastSeen(), 1);
    }

    /**
     * Protocol without its modulation, so that one transmitter that is identified as C4FM once and as LSM another time
     * stays one user.
     */
    static String getFamily(String protocol)
    {
        return protocol.startsWith("P25 Phase 1") ? "P25 Phase 1" : protocol;
    }

    private static String getCode(SurveyEntry entry)
    {
        for(String name: CODES)
        {
            String value = entry.getDetails().get(name);

            if(value != null && !value.isBlank())
            {
                Matcher hex = HEX_PART.matcher(value);
                return (name.equals("DCC") ? "Color Code" : name) + " " +
                    (name.equals("NAC") && hex.find() ? hex.group(1).toUpperCase(Locale.ROOT) : value.trim());
            }
        }

        for(String signaling: entry.getSignaling())
        {
            Matcher ctcss = CTCSS.matcher(signaling);

            if(ctcss.find())
            {
                return "CTCSS " + ctcss.group(1);
            }

            Matcher dcs = DCS.matcher(signaling);

            if(dcs.find())
            {
                return "DCS " + dcs.group(1);
            }
        }

        return null;
    }

    /**
     * Survey entry with this identity, to compare with the radio reference listings
     */
    public SurveyEntry toSurveyEntry(long frequency)
    {
        SurveyEntry entry = new SurveyEntry();
        entry.setFrequency(frequency);
        entry.setStatus(SurveyEntry.Status.IDENTIFIED);
        entry.setProtocol(protocol);
        entry.setChannelType(channelType);
        entry.setVendors(vendors);
        entry.setConfidence(confidence);
        entry.setDetails(new LinkedHashMap<>(details));
        entry.setSignaling(new ArrayList<>(signaling));
        return entry;
    }
}
