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
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests that survey results add up correctly in the signal log.
 */
class SignalLogSessionTest
{
    private static final long HOUR = 3_600_000L;
    private static final long START = 500_000 * HOUR;
    private static final long FREQUENCY = 154_130_000L;

    @TempDir
    Path mFolder;
    private SignalStore mStore;

    @BeforeEach
    void open()
    {
        mStore = new SignalStore(mFolder.resolve("db").resolve("signals"));
    }

    @AfterEach
    void close()
    {
        mStore.close();
    }

    private static SurveyEntry entry(int id, long frequency, int observations, long active, long observed,
                                     long lastSeen)
    {
        SurveyEntry entry = new SurveyEntry();
        entry.setId(id);
        entry.setFrequency(frequency);
        entry.setBandwidth(9_000);
        entry.setFirstSeen(START);
        entry.setLastSeen(lastSeen);
        entry.setObservations(observations);
        entry.setActiveMillis(active);
        entry.setObservedMillis(observed);
        entry.setPeakSnrDb(20);
        return entry;
    }

    private static SurveyEntry identified(SurveyEntry entry, String protocol, Map<String,String> details,
                                          List<String> signaling)
    {
        entry.setStatus(SurveyEntry.Status.IDENTIFIED);
        entry.setProtocol(protocol);
        entry.setConfidence(0.9);
        entry.setDetails(details);
        entry.setSignaling(signaling);
        entry.setLastAnalyzed(entry.getLastSeen());
        return entry;
    }

    private LoggedSignal only() throws SQLException
    {
        List<LoggedSignal> signals = mStore.list();
        assertEquals(1, signals.size(), signals.toString());
        return signals.getFirst();
    }

    @Test
    void runningTotalsAreAddedOnce() throws SQLException
    {
        SignalLogSession session = new SignalLogSession(mStore);
        session.merge(List.of(entry(0, FREQUENCY, 1, 1_000, 10_000, START)));
        assertFalse(only().isConfirmed(), "heard once may be noise");
        session.merge(List.of(entry(0, FREQUENCY, 4, 5_000, 60_000, START + HOUR)));
        session.merge(List.of(entry(0, FREQUENCY, 4, 5_000, 60_000, START + HOUR)));

        LoggedSignal signal = only();
        assertEquals(4, signal.observations());
        assertEquals(5_000, signal.activeMillis());
        assertEquals(60_000, signal.observedMillis());
        assertEquals(1, signal.sessions());
        assertEquals(20.0, signal.peakSnrDb());
        assertTrue(signal.isConfirmed());
        assertEquals(Map.of(START, 1_000L, START + HOUR, 4_000L), mStore.getActivity(signal.id(), 0));
    }

    @Test
    void laterSurveysAddToTheSameSignalAcrossRestarts() throws SQLException
    {
        new SignalLogSession(mStore).merge(List.of(entry(0, FREQUENCY, 3, 5_000, 60_000, START)));
        mStore.close();
        mStore = new SignalStore(mFolder.resolve("db").resolve("signals"));
        //Measured slightly off, and with another entry id
        new SignalLogSession(mStore).merge(List.of(entry(7, FREQUENCY + 900, 2, 1_000, 30_000, START + 24 * HOUR)));

        LoggedSignal signal = only();
        assertEquals(FREQUENCY, signal.frequency());
        assertEquals(5, signal.observations());
        assertEquals(6_000, signal.activeMillis());
        assertEquals(90_000, signal.observedMillis());
        assertEquals(2, signal.sessions());
        assertEquals(START, signal.firstSeen());
        assertEquals(START + 24 * HOUR, signal.lastSeen());
    }

    @Test
    void adjacentChannelsStayApart() throws SQLException
    {
        new SignalLogSession(mStore).merge(List.of(entry(0, 155_000_000L, 3, 1, 10, START),
            entry(1, 155_007_500L, 3, 1, 10, START)));
        assertEquals(2, mStore.list().size());
    }

    @Test
    void entriesThatTheSurveyMergesAreNotCountedTwice() throws SQLException
    {
        SignalLogSession session = new SignalLogSession(mStore);
        session.merge(List.of(entry(0, FREQUENCY, 5, 5_000, 60_000, START),
            entry(1, FREQUENCY + 5_000, 2, 2_000, 60_000, START)));
        assertEquals(2, mStore.list().size());
        //The survey found that the second was part of the first
        session.merge(List.of(entry(0, FREQUENCY, 7, 7_000, 60_000, START)));

        LoggedSignal signal = only();
        assertEquals(7, signal.observations());
        assertEquals(7_000, signal.activeMillis());
    }

    @Test
    void aSignalTheUserNamedIsKept() throws SQLException
    {
        SignalLogSession session = new SignalLogSession(mStore);
        session.merge(List.of(entry(0, FREQUENCY, 5, 5_000, 60_000, START),
            entry(1, FREQUENCY + 5_000, 2, 2_000, 60_000, START)));
        Long second = mStore.find(FREQUENCY + 5_000, 100);
        assertTrue(mStore.annotate(second, "Mine", null, false));
        session.merge(List.of(entry(0, FREQUENCY, 7, 7_000, 60_000, START)));

        assertEquals(2, mStore.list().size());
        assertEquals("Mine", mStore.get(second).label());
        assertEquals(0, mStore.get(second).observations());
    }

    @Test
    void usersOfOneFrequencyAreKeptApart() throws SQLException
    {
        new SignalLogSession(mStore).merge(List.of(identified(entry(0, FREQUENCY, 3, 1, 10, START),
            "P25 Phase 1 C4FM", Map.of("NAC", "827/x33B"), List.of())));
        new SignalLogSession(mStore).merge(List.of(identified(entry(0, FREQUENCY, 3, 1, 10, START + HOUR),
            "P25 Phase 1 C4FM", Map.of("NAC", "659/x293"), List.of())));
        //The first again, with the other modulation
        new SignalLogSession(mStore).merge(List.of(identified(entry(0, FREQUENCY, 3, 1, 10, START + 2 * HOUR),
            "P25 Phase 1 LSM", Map.of("NAC", "827/x33B"), List.of())));

        List<SignalIdentity> users = only().identities();
        assertEquals(List.of("NAC 33B", "NAC 293"), users.stream().map(SignalIdentity::code).toList());
        assertEquals(2, users.getFirst().times());
        assertEquals(START, users.getFirst().firstSeen());
    }

    @Test
    void theEdgesOfAStrongSignalAreTheSameUser() throws SQLException
    {
        Map<String,String> nac = Map.of("NAC", "279/x117");
        SignalLogSession session = new SignalLogSession(mStore);
        session.merge(List.of(identified(entry(0, 155_887_500L, 5, 5_000, 60_000, START), "P25 Phase 1 C4FM", nac,
            List.of()), entry(1, 155_893_700L, 2, 1_000, 60_000, START)));
        assertEquals(2, mStore.list().size());
        session.merge(List.of(identified(entry(0, 155_887_500L, 5, 5_000, 60_000, START), "P25 Phase 1 C4FM", nac,
            List.of()), identified(entry(1, 155_893_700L, 3, 2_000, 60_000, START), "P25 Phase 1 C4FM", nac,
            List.of())));

        LoggedSignal signal = only();
        assertEquals(155_887_500L, signal.frequency());
        assertEquals(8, signal.observations());
        assertEquals(1, signal.identities().size());

        //The next channel with the same NAC is another transmitter
        new SignalLogSession(mStore).merge(List.of(identified(entry(0, 155_895_000L, 3, 1, 10, START),
            "P25 Phase 1 C4FM", nac, List.of())));
        assertEquals(2, mStore.list().size());
    }

    @Test
    void duplicatesFromEarlierSurveysAreMerged() throws SQLException
    {
        Map<String,String> details = Map.of("NAC", "279/x117");
        long kept = mStore.add(155_887_500L, 9_000, START, START);
        long duplicate = mStore.add(155_892_000L, 9_000, START - HOUR, START);
        long named = mStore.add(155_885_000L, 9_000, START, START);
        long neighbor = mStore.add(155_895_000L, 9_000, START, START);
        mStore.addActivity(kept, new SignalStore.Activity(START, START, 5, 5_000, 60_000, 20.0, true));
        mStore.addActivity(duplicate, new SignalStore.Activity(START - HOUR, START, 2, 2_000, 50_000, 30.0, true));
        mStore.annotate(named, "Named", null, false);

        for(long id: List.of(kept, duplicate, named, neighbor))
        {
            String nac = id == neighbor ? "659/x293" : details.get("NAC");
            mStore.addIdentity(id, SignalIdentity.of(identified(entry(0, 1, 1, 1, 1, START), "P25 Phase 1 C4FM",
                Map.of("NAC", nac), List.of())), true);
        }

        assertEquals(1, mStore.consolidate(SignalLogSession.SAME_USER_TOLERANCE_HZ));
        assertNull(mStore.get(duplicate));
        LoggedSignal signal = mStore.get(kept);
        assertEquals(155_887_500L, signal.frequency());
        assertEquals(7, signal.observations());
        assertEquals(7_000, signal.activeMillis());
        assertEquals(60_000, signal.observedMillis());
        assertEquals(1, signal.sessions());
        assertEquals(30.0, signal.peakSnrDb());
        assertEquals(START - HOUR, signal.firstSeen());
        assertEquals(2, signal.identities().getFirst().times());
        assertEquals(Map.of(START, 7_000L), mStore.getActivity(kept, 0));
        assertEquals(3, mStore.list().size());
    }

    @Test
    void aToneFoundLaterBelongsToTheSameUser() throws SQLException
    {
        SignalLogSession session = new SignalLogSession(mStore);
        session.merge(List.of(identified(entry(0, FREQUENCY, 3, 1, 10, START), "Analog FM", Map.of(), List.of())));
        assertNull(only().identities().getFirst().code());
        session.merge(List.of(identified(entry(0, FREQUENCY, 4, 2, 20, START), "Analog FM", Map.of(),
            List.of("CTCSS 114.8 Hz (2A)"))));
        assertEquals(List.of("CTCSS 114.8"), only().identities().stream().map(SignalIdentity::code).toList());

        //Heard too briefly for its tone: not a second user
        new SignalLogSession(mStore).merge(List.of(identified(entry(0, FREQUENCY, 1, 1, 10, START + HOUR), "Analog FM",
            Map.of(), List.of())));
        assertEquals(1, only().identities().size());
    }

    @Test
    void anIdentifiedSignalKeepsItsLastTime() throws SQLException
    {
        SignalLogSession session = new SignalLogSession(mStore);
        session.merge(List.of(identified(entry(0, FREQUENCY, 3, 1, 10, START), "DMR", Map.of("Color Code", "5"),
            List.of())));
        session.merge(List.of(identified(entry(0, FREQUENCY, 9, 5, 50, START + HOUR), "DMR", Map.of("Color Code", "5"),
            List.of())));

        SignalIdentity user = only().identities().getFirst();
        assertEquals("Color Code 5", user.code());
        assertEquals(1, user.times());
        assertEquals(START + HOUR, user.lastSeen());
    }

    @Test
    void aFailureStoresNothingAndIsMadeUpFor() throws SQLException
    {
        SignalLogSession session = new SignalLogSession(mStore);
        session.merge(List.of(entry(0, FREQUENCY, 3, 1_000, 10_000, START)));
        SurveyEntry broken = identified(entry(1, 155_000_000L, 3, 1, 10, START), "x".repeat(300), Map.of(), List.of());
        assertThrows(SQLException.class, () -> session.merge(List.of(entry(0, FREQUENCY, 5, 2_000, 20_000, START),
            broken)));
        assertEquals(3, only().observations());
        session.merge(List.of(entry(0, FREQUENCY, 6, 3_000, 30_000, START)));
        assertEquals(6, only().observations());
        assertEquals(3_000, only().activeMillis());
    }

    @Test
    void aSignalIdentifiedBeforeItsActivityIsCountedIsKept() throws SQLException
    {
        SignalLogSession session = new SignalLogSession(mStore);
        session.merge(List.of(entry(0, FREQUENCY, 0, 0, 0, START), identified(entry(1, 155_000_000L, 0, 0, 0, START),
            "DMR", Map.of("Color Code", "5"), List.of())));
        assertEquals(155_000_000L, only().frequency());
        assertTrue(only().isConfirmed());
        session.merge(List.of(identified(entry(1, 155_000_000L, 1, 2_000, 30_000, START), "DMR",
            Map.of("Color Code", "5"), List.of())));
        assertEquals(1, only().observations());
        assertEquals(1, only().sessions());
    }

    @Test
    void oldActivityIsPruned() throws SQLException
    {
        new SignalLogSession(mStore).merge(List.of(entry(0, FREQUENCY, 3, 1_000, 10_000, START)));
        mStore.prune(START + 399L * 24 * HOUR);
        assertEquals(1, mStore.getActivity(only().id(), 0).size());
        mStore.prune(START + 402L * 24 * HOUR);
        assertTrue(mStore.getActivity(only().id(), 0).isEmpty());
        assertEquals(1_000, only().activeMillis());
    }

    @Test
    void settingsAreCheckedAndKept()
    {
        SignalLogConfiguration defaults = SignalLogConfiguration.fromJson(null);
        assertFalse(defaults.enabled());
        assertEquals(List.of(SignalLogConfiguration.DEFAULT_RANGE), defaults.ranges());
        assertNull(defaults.check());
        assertNotNull(new SignalLogConfiguration(true, " ", null, 6).check());
        assertNotNull(new SignalLogConfiguration(true, "RSP", List.of(new SignalLogConfiguration.SignalRange(5, 5)), 6)
            .check());

        SignalLogConfiguration set = new SignalLogConfiguration(true, "RSP",
            List.of(new SignalLogConfiguration.SignalRange(1, 2)), 99);
        assertEquals(SignalLogConfiguration.MAX_SESSION_HOURS, set.sessionHours());
        assertEquals(set, SignalLogConfiguration.fromJson(set.toJson()));
    }
}
