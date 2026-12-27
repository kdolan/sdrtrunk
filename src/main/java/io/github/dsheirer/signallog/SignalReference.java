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
import io.github.dsheirer.module.survey.SurveyReference;
import io.github.dsheirer.module.survey.SurveyReference.Comparison;
import io.github.dsheirer.module.survey.SurveyReference.Status;
import io.github.dsheirer.service.radioreference.RadioReferenceFrequencyIndex.RankedCandidate;
import io.github.dsheirer.service.radioreference.SiteRecord;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BiFunction;

/**
 * Finds the radio reference listing that a signal agrees with best.
 *
 * Many towns share a frequency and most of them use the same mode, so agreeing on the mode says little.  What counts is
 * the code: the NAC, tone or color code.
 */
public final class SignalReference
{
    private SignalReference()
    {
    }

    private record Ranked(Comparison comparison, long offsetHz)
    {
        /**
         * Distance for sorting: a listing without a location comes last
         */
        private double distance()
        {
            return Double.isNaN(comparison.distanceKilometers()) ? Double.MAX_VALUE : comparison.distanceKilometers();
        }
    }

    /**
     * Compares a user of a frequency with the listings around the frequency.
     * @param frequency in Hertz
     * @param identity of the user, or null for a signal that isn't identified
     * @param candidates listed near the frequency
     * @param sites finds a trunked site by radio reference system and site id, or returns null
     * @return best comparison
     */
    public static Comparison compare(long frequency, SignalIdentity identity, List<RankedCandidate> candidates,
                                     BiFunction<Integer,Integer,SiteRecord> sites)
    {
        SurveyEntry entry = identity != null ? identity.toSurveyEntry(frequency) : new SurveyEntry();
        String code = identity != null ? identity.code() : null;
        List<Ranked> ranked = new ArrayList<>();

        for(RankedCandidate candidate: candidates)
        {
            Comparison comparison = checkCode(SurveyReference.compare(entry, List.of(candidate), sites), code);
            long offset = Math.abs(candidate.candidate().frequencyHz() - frequency);

            //A strong signal can be measured off its channel.  Further off, only the code can tell that it's the same.
            if(offset <= SurveyReference.TOLERANCE_HZ ||
                comparison.status() == Status.MATCH && agreesOnCode(comparison))
            {
                ranked.add(new Ranked(comparison, offset));
            }
        }

        return ranked.stream().min(Comparator.comparingInt((Ranked r) -> r.comparison().status().getRank())
                .thenComparingInt(r -> agreesOnCode(r.comparison()) ? 0 : 1)
                .thenComparingDouble(Ranked::distance)
                .thenComparingLong(Ranked::offsetHz))
            .map(Ranked::comparison)
            .orElseGet(() -> SurveyReference.compare(entry, List.of(), sites));
    }

    /**
     * Indicates if the signal and the listing agree on more than the protocol
     */
    public static boolean agreesOnCode(Comparison comparison)
    {
        return comparison.agreements().stream().anyMatch(agreement -> !agreement.startsWith("Protocol") &&
            !agreement.startsWith("Analog voice channel"));
    }

    /**
     * A match on the protocol alone, when the signal has a code and the listing has another kind of code, isn't a match
     */
    private static Comparison checkCode(Comparison comparison, String code)
    {
        if(comparison.status() != Status.MATCH || code == null || comparison.candidate() == null ||
            comparison.candidate().tone() == null || comparison.candidate().tone().isBlank() ||
            comparison.candidate().tone().trim().equalsIgnoreCase("CSQ") || agreesOnCode(comparison))
        {
            return comparison;
        }

        List<String> differences = new ArrayList<>(comparison.differences());
        differences.add(code + ", listed " + comparison.candidate().tone().trim());
        return new Comparison(Status.PARTIAL, comparison.candidate(), comparison.site(),
            comparison.distanceKilometers(), comparison.agreements(), differences);
    }
}
