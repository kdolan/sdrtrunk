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

import io.github.dsheirer.module.survey.SurveyReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * How sure it is that a logged signal is what the log says.  The log keeps everything, since a doubtful detection can
 * prove useful later, but shows only the reliable signals unless asked.
 *
 * @param level of reliability
 * @param reason why the signal isn't reliable, or null
 * @param related frequency in Hertz of the stronger signal that this one may come from, or null
 */
public record SignalQuality(Level level, String reason, Long related)
{
    public enum Level
    {
        /**
         * Identified, without a reason for doubt, or described by the user
         */
        RELIABLE,
        /**
         * Identified, but probably wrongly, or not a transmitter of its own
         */
        DOUBTFUL,
        /**
         * Heard, but not identified
         */
        UNIDENTIFIED
    }

    private static final SignalQuality GOOD = new SignalQuality(Level.RELIABLE, null, null);
    /**
     * A transmitter's code on another frequency this much weaker, where it isn't listed, is probably made in the
     * receiver
     */
    static final double GHOST_DB = 20.0;
    /**
     * A signal this near a stronger one with the same code is its edge
     */
    static final long EDGE_HZ = 16_000;
    /**
     * Weaker, one identification isn't enough
     */
    static final double WEAK_DB = 18.0;
    /**
     * The detector of this protocol takes weak signals of other kinds for its own
     */
    private static final String UNRELIABLE_PROTOCOL = "P25 HVD-SMR";
    private static final double UNRELIABLE_PROTOCOL_DB = 30.0;

    /**
     * Indicates if the identification is probably wrong
     */
    public static boolean isDoubtful(SignalIdentity identity, LoggedSignal signal)
    {
        return identity.protocol().startsWith(UNRELIABLE_PROTOCOL) && (signal.identities().size() > 1 ||
            signal.peakSnrDb() == null || signal.peakSnrDb() < UNRELIABLE_PROTOCOL_DB);
    }

    /**
     * Assesses all the signals of the log, which it takes to find those that come from another.
     * @param signals in the log
     * @param comparison of a signal and one of its users with the listings, or null when they can't be looked up
     * @return quality by the signal's id
     */
    public static Map<Long,SignalQuality> assess(List<LoggedSignal> signals,
        BiFunction<LoggedSignal,SignalIdentity,SurveyReference.Comparison> comparison)
    {
        Map<String,List<LoggedSignal>> users = new HashMap<>();

        for(LoggedSignal signal: signals)
        {
            for(SignalIdentity identity: signal.identities())
            {
                if(identity.code() != null)
                {
                    users.computeIfAbsent(identity.key(), key -> new ArrayList<>()).add(signal);
                }
            }
        }

        Map<Long,SignalQuality> qualities = new HashMap<>();

        for(LoggedSignal signal: signals)
        {
            qualities.put(signal.id(), assess(signal, users, comparison));
        }

        return qualities;
    }

    private static SignalQuality assess(LoggedSignal signal, Map<String,List<LoggedSignal>> users,
        BiFunction<LoggedSignal,SignalIdentity,SurveyReference.Comparison> comparison)
    {
        if(signal.label() != null || signal.notes() != null)
        {
            return GOOD;
        }

        if(signal.identities().isEmpty())
        {
            return new SignalQuality(Level.UNIDENTIFIED, signal.isConfirmed() ? "Not identified yet" :
                "Heard only once or twice, so it may be noise", null);
        }

        List<SignalIdentity> credible = signal.identities().stream()
            .filter(identity -> !isDoubtful(identity, signal)).toList();

        if(credible.isEmpty())
        {
            return new SignalQuality(Level.DOUBTFUL, "Weak signals of other kinds are often taken for " +
                UNRELIABLE_PROTOCOL, null);
        }

        for(SignalIdentity identity: credible)
        {
            SurveyReference.Comparison compared = comparison.apply(signal, identity);

            if(compared != null && compared.status() == SurveyReference.Status.MATCH &&
                SignalReference.agreesOnCode(compared))
            {
                return GOOD;
            }
        }

        double strength = strength(signal);
        SignalQuality doubt = null;

        for(SignalIdentity identity: credible)
        {
            LoggedSignal source = identity.code() == null ? null : findSource(signal, identity,
                users.get(identity.key()));

            if(source == null)
            {
                doubt = null;
                break;
            }

            String frequency = String.format("%.4f MHz", source.frequency() / 1E6);
            doubt = new SignalQuality(Level.DOUBTFUL, Math.abs(source.frequency() - signal.frequency()) <= EDGE_HZ ?
                "Probably the edge of the stronger signal on " + frequency + ", which has the same " + identity.code() :
                "Probably a ghost of the signal on " + frequency + ", which has the same " + identity.code() + " and is " +
                    Math.round(strength(source) - strength) + " dB stronger", source.frequency());
        }

        if(doubt != null)
        {
            return doubt;
        }

        if(strength < WEAK_DB && credible.stream().mapToInt(SignalIdentity::times).sum() < 2)
        {
            return new SignalQuality(Level.DOUBTFUL, "Weak, and identified only once", null);
        }

        return GOOD;
    }

    /**
     * Finds the strongest signal that another one with the same code may come from.  A source is heard at least as often
     * as what comes from it.
     */
    private static LoggedSignal findSource(LoggedSignal signal, SignalIdentity identity,
                                           List<LoggedSignal> candidates)
    {
        LoggedSignal source = null;

        for(LoggedSignal candidate: candidates)
        {
            double difference = strength(candidate) - strength(signal);
            boolean near = Math.abs(candidate.frequency() - signal.frequency()) <= EDGE_HZ;

            boolean often = candidate.identities().stream().anyMatch(other -> other.key().equals(identity.key()) &&
                other.times() >= identity.times());

            if(candidate.id() != signal.id() && often && (difference >= GHOST_DB || (near && difference > 0)) &&
                (source == null || strength(candidate) > strength(source)))
            {
                source = candidate;
            }
        }

        return source;
    }

    private static double strength(LoggedSignal signal)
    {
        return signal.peakSnrDb() != null ? signal.peakSnrDb() : 0;
    }
}
