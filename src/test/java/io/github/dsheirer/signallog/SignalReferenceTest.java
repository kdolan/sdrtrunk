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

import io.github.dsheirer.module.survey.SurveyReference.Comparison;
import io.github.dsheirer.module.survey.SurveyReference.Status;
import io.github.dsheirer.service.radioreference.FrequencyCandidate;
import io.github.dsheirer.service.radioreference.RadioReferenceFrequencyIndex.RankedCandidate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Tests the choice of the radio reference listing for a signal.
 */
class SignalReferenceTest
{
    private static final long FREQUENCY = 154_190_000L;

    private static RankedCandidate listing(String tag, long frequency, String mode, String tone, double distance)
    {
        return new RankedCandidate(new FrequencyCandidate(frequency, tag, tag, mode, tone, null, false, "County", 43.0,
            -71.0, null, null), distance, frequency - FREQUENCY);
    }

    private static SignalIdentity analog(String signaling)
    {
        String code = signaling == null ? null : signaling.replace(" Hz", "");
        return new SignalIdentity("Analog FM|" + code, code, "Analog FM", "Voice", null, 0.9, Map.of(),
            signaling == null ? List.of() : List.of(signaling), 0, 0, 1);
    }

    private static SignalIdentity p25(String nac)
    {
        return new SignalIdentity("P25 Phase 1|NAC " + nac, "NAC " + nac, "P25 Phase 1 C4FM", null, null, 0.9,
            Map.of("NAC", Integer.parseInt(nac, 16) + "/x" + nac), List.of(), 0, 0, 1);
    }

    private static Comparison compare(SignalIdentity identity, RankedCandidate... listings)
    {
        return SignalReference.compare(FREQUENCY, identity, List.of(listings), (system, site) -> null);
    }

    @Test
    void theToneDecidesBetweenTowns()
    {
        Comparison comparison = compare(analog("CTCSS 136.5 Hz"), listing("Near", FREQUENCY, "FMN", "065 DPL", 5),
            listing("No tone", FREQUENCY, "FMN", null, 6), listing("Far", FREQUENCY, "FMN", "136.5 PL", 60));
        assertEquals("Far", comparison.candidate().alphaTag());
        assertEquals(Status.MATCH, comparison.status());
    }

    @Test
    void agreeingOnlyOnTheModeIsNotAMatchWhenTheCodesDiffer()
    {
        Comparison comparison = compare(analog("CTCSS 136.5 Hz"), listing("Near", FREQUENCY, "FMN", "065 DPL", 5));
        assertEquals(Status.PARTIAL, comparison.status());
        assertEquals(List.of("CTCSS 136.5, listed 065 DPL"), comparison.differences());
    }

    @Test
    void theNearestWinsWhenNothingElseDecides()
    {
        assertEquals("Near", compare(analog(null), listing("Far", FREQUENCY, "FMN", "100.0 PL", 60),
            listing("Near", FREQUENCY, "FMN", "110.9 PL", 5)).candidate().alphaTag());
        assertEquals("Near", compare(null, listing("Far", FREQUENCY, "FMN", null, 60),
            listing("Near", FREQUENCY, "P25", null, 5)).candidate().alphaTag());
    }

    @Test
    void aListingFurtherOffNeedsTheSameCode()
    {
        RankedCandidate off = listing("Salem Fire", FREQUENCY + 5_000, "P25", "117 NAC", 5);
        assertEquals("Salem Fire", compare(p25("117"), off).candidate().alphaTag());
        assertNull(compare(p25("293"), off).candidate());
        assertEquals(Status.NOT_LISTED, compare(p25("293"), off).status());
        assertEquals(Status.NOT_LISTED, compare(null, off).status());
    }
}
