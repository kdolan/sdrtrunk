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
import io.github.dsheirer.signallog.SignalQuality.Level;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real signals are told apart from those that only seem to be
 */
class SignalQualityTest
{
    private static SignalIdentity user(String protocol, String code, int times)
    {
        return new SignalIdentity(protocol + "|" + code, code, protocol, null, null, 1.0, Map.of(), List.of(), 0, 0, times);
    }

    private static LoggedSignal signal(long id, double megahertz, double snr, String label, SignalIdentity... users)
    {
        return new LoggedSignal(id, Math.round(megahertz * 1E6), 12_500, 0, 0, 10, 60_000, 600_000, snr, 1, label, null,
            false, List.of(users));
    }

    private static SignalQuality quality(LoggedSignal signal, LoggedSignal... others)
    {
        List<LoggedSignal> signals = new java.util.ArrayList<>(List.of(others));
        signals.add(signal);
        return SignalQuality.assess(signals, (logged, identity) -> null).get(signal.id());
    }

    private static final LoggedSignal STRONG = signal(1, 151.01, 57, null, user("P25", "NAC 827", 3));

    @Test
    void ghostsAndEdges()
    {
        assertEquals(Level.RELIABLE, quality(STRONG).level());
        SignalQuality ghost = quality(signal(2, 157.7837, 21, null, user("P25", "NAC 827", 1)), STRONG);
        assertEquals(Level.DOUBTFUL, ghost.level());
        assertTrue(ghost.reason().contains("ghost") && ghost.reason().contains("151.0100"), ghost.reason());
        assertEquals(151_010_000L, ghost.related());
        SignalQuality edge = quality(signal(2, 151.0175, 45, null, user("P25", "NAC 827", 1)), STRONG);
        assertTrue(edge.reason().contains("edge"), edge.reason());
        assertEquals(Level.RELIABLE, quality(signal(2, 155.6636, 52, null, user("P25", "NAC 827", 1)), STRONG).level(),
            "Nearly as strong: another transmitter of the same agency");
        assertEquals(Level.RELIABLE, quality(signal(2, 157.7837, 21, null, user("P25", "NAC 293", 1)), STRONG).level(),
            "Another code");
        assertEquals(Level.RELIABLE, quality(signal(2, 154.65, 22, null, user("P25", "NAC 827", 4)), STRONG).level(),
            "Heard more often than what it would come from");
        assertEquals(Level.RELIABLE, quality(signal(2, 157.7837, 21, "Mine", user("P25", "NAC 827", 1)), STRONG).level(),
            "The user knows better");
    }

    @Test
    void listedSignalIsReliable()
    {
        LoggedSignal weak = signal(2, 156.06, 15, null, user("P25", "NAC 827", 1));
        SurveyReference.Comparison match = new SurveyReference.Comparison(SurveyReference.Status.MATCH, null, null, 1,
            List.of("Protocol P25", "NAC 827"), List.of());
        assertEquals(Level.RELIABLE, SignalQuality.assess(List.of(STRONG, weak), (logged, identity) -> match).get(2L)
            .level());
        SurveyReference.Comparison protocolOnly = new SurveyReference.Comparison(SurveyReference.Status.MATCH, null, null,
            1, List.of("Protocol P25"), List.of());
        assertEquals(Level.DOUBTFUL, SignalQuality.assess(List.of(STRONG, weak), (logged, identity) -> protocolOnly)
            .get(2L).level());
    }

    @Test
    void weakAndMistakenIdentifications()
    {
        assertEquals(Level.UNIDENTIFIED, quality(signal(2, 155, 40, null)).level());
        assertEquals(Level.DOUBTFUL, quality(signal(2, 155, 15, null, user("Analog FM", "CTCSS 100.0", 1))).level());
        assertEquals(Level.RELIABLE, quality(signal(2, 155, 15, null, user("Analog FM", "CTCSS 100.0", 2))).level());
        assertEquals(Level.DOUBTFUL, quality(signal(2, 152.6, 25, null, user("P25 HVD-SMR", null, 5))).level());
        LoggedSignal pager = signal(2, 152.6, 46, null, user("P25 HVD-SMR", null, 1), user("FLEX 3200/4", null, 1));
        assertEquals(Level.RELIABLE, quality(pager).level());
        assertTrue(SignalQuality.isDoubtful(pager.identities().getFirst(), pager));
    }
}
