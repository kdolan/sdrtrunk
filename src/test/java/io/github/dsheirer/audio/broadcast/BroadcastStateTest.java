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

import io.github.dsheirer.audio.broadcast.rdioscanner.RdioScannerConfiguration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import javafx.beans.Observable;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Streams change their state on their own threads
 */
class BroadcastStateTest
{
    private static class Stream extends AbstractAudioBroadcaster<RdioScannerConfiguration>
    {
        private Stream()
        {
            super(new RdioScannerConfiguration());
        }

        @Override
        public void start()
        {
        }

        @Override
        public void stop()
        {
        }

        @Override
        public void dispose()
        {
        }

        @Override
        public int getAudioQueueSize()
        {
            return 0;
        }

        @Override
        public void receive(AudioRecording recording)
        {
        }
    }

    /**
     * Test: streams that all lose and regain their connection at once, as in an internet outage, don't break the list
     * of streams that observes them.  JavaFX hands the errors of such a list to the thread's exception handler, and the
     * thread goes on.
     */
    @Test
    void simultaneousStateChanges() throws Exception
    {
        ObservableList<Stream> list = FXCollections.observableArrayList(stream ->
            new Observable[]{stream.broadcastStateProperty(), stream.lastBadBroadcastStateProperty()});
        list.addListener((javafx.collections.ListChangeListener<Stream>)change -> {
            while(change.next())
            {
                change.wasUpdated();
            }
        });
        AtomicReference<Throwable> error = new AtomicReference<>();
        List<Thread> threads = new ArrayList<>();

        for(int x = 0; x < 16; x++)
        {
            Stream stream = new Stream();
            list.add(stream);
            threads.add(new Thread(() -> {
                try
                {
                    for(int change = 0; change < 5_000; change++)
                    {
                        stream.setBroadcastState(change % 2 == 0 ? BroadcastState.TEMPORARY_BROADCAST_ERROR :
                            BroadcastState.CONNECTED);
                        assertEquals(change % 2 == 0 ? BroadcastState.TEMPORARY_BROADCAST_ERROR :
                            BroadcastState.CONNECTED, stream.getBroadcastState());
                    }
                }
                catch(Throwable t)
                {
                    error.compareAndSet(null, t);
                }
            }));
        }

        AtomicReference<Throwable> listError = new AtomicReference<>();

        for(Thread thread: threads)
        {
            thread.setUncaughtExceptionHandler((t, e) -> listError.compareAndSet(null, e));
            thread.start();
        }

        for(Thread thread: threads)
        {
            thread.join();
        }

        assertNull(error.get(), "The change of state failed");
        assertNull(listError.get(), "The list failed");
    }
}
