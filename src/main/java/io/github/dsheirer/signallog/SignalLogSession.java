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
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Adds the results of one survey to the signal log while the survey runs.
 *
 * A survey's results are running totals, and entries merge as the survey learns that two detections are one signal.  So
 * the session remembers what it added to each signal, and stores the difference each time.
 *
 * Not thread safe.
 */
public class SignalLogSession
{
    /**
     * Largest frequency difference for a detection to be a signal in the log.  Less than half of the 7.5 kHz VHF
     * channel spacing.
     */
    static final long TOLERANCE_HZ = 2_500;
    /**
     * Largest frequency difference for two detections with the same code, e.g. a NAC, to be one transmitter.  The edges
     * of a strong signal can be detected as signals of their own.  Less than the VHF channel spacing.
     */
    static final long SAME_USER_TOLERANCE_HZ = 7_000;

    private final SignalStore mStore;
    private State mState = new State();

    /**
     * What the session stored so far
     */
    private static class State
    {
        //Activity added to each signal
        private final Map<Long,Totals> mAdded = new HashMap<>();
        //Key of the user last recorded for each survey entry
        private final Map<Integer,String> mKeys = new HashMap<>();
        //Users without a code that this session was the first to record
        private final Set<String> mUncoded = new HashSet<>();

        private State copy()
        {
            State copy = new State();
            copy.mAdded.putAll(mAdded);
            copy.mKeys.putAll(mKeys);
            copy.mUncoded.addAll(mUncoded);
            return copy;
        }
    }

    private record Totals(long observations, long activeMillis, long observedMillis)
    {
        private static final Totals NONE = new Totals(0, 0, 0);

        /**
         * Adds an entry.  Two entries of one signal were observed through the same dwells, so the observed time doesn't
         * add up.
         */
        private Totals plus(SurveyEntry entry)
        {
            long observed = Math.max(observedMillis, entry.getObservedMillis());
            return new Totals(observations + entry.getObservations(),
                Math.min(observed, activeMillis + entry.getActiveMillis()), observed);
        }
    }

    public SignalLogSession(SignalStore store)
    {
        mStore = store;
    }

    /**
     * Stores what changed since the last call.
     * @param entries all of the survey's entries
     */
    public void merge(Collection<SurveyEntry> entries) throws SQLException
    {
        //Works on a copy: when storing fails nothing is stored, and the next call makes up for it
        State state = mState.copy();
        mStore.inTransaction(() -> store(entries, state));
        mState = state;
    }

    private void store(Collection<SurveyEntry> entries, State state) throws SQLException
    {
        Map<Long,List<SurveyEntry>> signals = new HashMap<>();

        for(SurveyEntry entry: entries)
        {
            //The survey counts activity at the end of each dwell.  Identifying a signal can be quicker.
            if(entry.getObservations() > 0 || SignalIdentity.of(entry) != null)
            {
                signals.computeIfAbsent(findOrAdd(entry), key -> new ArrayList<>()).add(entry);
            }
        }

        for(Map.Entry<Long,List<SurveyEntry>> signal: signals.entrySet())
        {
            addActivity(signal.getKey(), signal.getValue(), state);

            for(SurveyEntry entry: signal.getValue())
            {
                identify(signal.getKey(), entry, state);
            }
        }

        //The survey merged all of a signal's entries into a neighbor, which has their activity now
        for(Long id: new ArrayList<>(state.mAdded.keySet()))
        {
            if(!signals.containsKey(id))
            {
                Totals added = state.mAdded.remove(id);
                LoggedSignal signal = mStore.get(id);

                if(signal != null)
                {
                    mStore.addActivity(id, new SignalStore.Activity(signal.firstSeen(), signal.lastSeen(),
                        -added.observations(), -added.activeMillis(), -added.observedMillis(), null, false));
                    mStore.removeIfEmpty(id);
                }
            }
        }
    }

    /**
     * Finds the entry's signal in the log, or adds it.
     * @return id
     */
    private long findOrAdd(SurveyEntry entry) throws SQLException
    {
        SignalIdentity identity = SignalIdentity.of(entry);
        Long id = identity != null && identity.code() != null ?
            mStore.findIdentity(identity.key(), entry.getFrequency(), SAME_USER_TOLERANCE_HZ) : null;

        if(id == null)
        {
            id = mStore.find(entry.getFrequency(), TOLERANCE_HZ);
        }

        return id != null ? id : mStore.add(entry.getFrequency(), entry.getBandwidth(), entry.getFirstSeen(),
            entry.getLastSeen());
    }

    private void addActivity(long id, List<SurveyEntry> entries, State state) throws SQLException
    {
        Totals total = Totals.NONE;
        long firstSeen = Long.MAX_VALUE;
        long lastSeen = 0;
        double peak = Double.NEGATIVE_INFINITY;

        for(SurveyEntry entry: entries)
        {
            total = total.plus(entry);
            firstSeen = Math.min(firstSeen, entry.getFirstSeen());
            lastSeen = Math.max(lastSeen, entry.getLastSeen());

            if(!Double.isNaN(entry.getPeakSnrDb()))
            {
                peak = Math.max(peak, entry.getPeakSnrDb());
            }
        }

        Totals added = state.mAdded.put(id, total);

        if(total.equals(added))
        {
            return;
        }

        boolean first = added == null;
        Totals base = first ? Totals.NONE : added;
        mStore.addActivity(id, new SignalStore.Activity(firstSeen, lastSeen, total.observations() - base.observations(),
            total.activeMillis() - base.activeMillis(), total.observedMillis() - base.observedMillis(),
            Double.isInfinite(peak) ? null : peak, first));
    }

    private void identify(long id, SurveyEntry entry, State state) throws SQLException
    {
        SignalIdentity identity = SignalIdentity.of(entry);

        if(identity == null)
        {
            return;
        }

        String previousKey = state.mKeys.get(entry.getId());

        if(identity.key().equals(previousKey))
        {
            //The survey doesn't analyze an identified signal again, so what is heard since is taken to be the same user
            mStore.seeIdentity(id, identity.key(), entry.getLastSeen());
            return;
        }

        LoggedSignal signal = mStore.get(id);
        String family = SignalIdentity.getFamily(identity.protocol());
        String uncoded = id + "|" + family;

        if(identity.code() == null)
        {
            //Without a code, it can't be told apart from a user that is already known by its code
            if(signal.identities().stream().anyMatch(known -> known.code() != null &&
                SignalIdentity.getFamily(known.protocol()).equals(family)))
            {
                return;
            }

            if(signal.identities().stream().noneMatch(known -> known.key().equals(family)))
            {
                state.mUncoded.add(uncoded);
            }
        }
        else if(state.mUncoded.remove(uncoded))
        {
            //The same user, which this session recorded before it found the code
            mStore.removeIdentity(id, family);
        }

        mStore.addIdentity(id, identity, true);
        state.mKeys.put(entry.getId(), identity.key());

        if(signal.identities().isEmpty())
        {
            mStore.setChannel(id, entry.getFrequency(), entry.getBandwidth());
        }
    }
}
