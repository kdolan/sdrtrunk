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

package io.github.dsheirer.module.survey;

import io.github.dsheirer.record.wave.WaveWriter;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;

/**
 * Captured baseband that a survey holds in memory until it's analyzed.  Each chunk has the path of the file that it
 * becomes if the survey keeps it.  Thread safe.
 */
class SurveyBuffer
{
    private static final long MAXIMUM_BYTES = 1024L * 1024 * 1024;
    private final Map<Path,Samples> mChunks = new HashMap<>();
    private final long mLimit;
    private long mBytes;

    /**
     * Samples of a chunk
     * @param data 16-bit little endian I and Q
     * @param sampleRate in Hertz
     */
    record Samples(byte[] data, double sampleRate)
    {
        private AudioFormat getFormat()
        {
            return new AudioFormat((float)sampleRate, 16, 2, true, false);
        }

        AudioInputStream open()
        {
            return new AudioInputStream(new ByteArrayInputStream(data), getFormat(),
                data.length / SurveyChannelCapture.BYTES_PER_SAMPLE);
        }
    }

    SurveyBuffer()
    {
        this(Math.min(MAXIMUM_BYTES, Runtime.getRuntime().maxMemory() / 8));
    }

    SurveyBuffer(long limit)
    {
        mLimit = limit;
    }

    synchronized void add(Path file, Samples samples)
    {
        Samples previous = mChunks.put(file, samples);
        mBytes += samples.data().length - (previous != null ? previous.data().length : 0);
    }

    /**
     * Samples of a chunk, or null when it isn't in memory
     */
    synchronized Samples get(Path file)
    {
        return mChunks.get(file);
    }

    synchronized boolean contains(Path file)
    {
        return mChunks.containsKey(file);
    }

    synchronized void remove(Path file)
    {
        Samples removed = mChunks.remove(file);

        if(removed != null)
        {
            mBytes -= removed.data().length;
        }
    }

    /**
     * Gives up every chunk
     * @return paths of the chunks
     */
    synchronized Set<Path> clear()
    {
        Set<Path> files = Set.copyOf(mChunks.keySet());
        mChunks.clear();
        mBytes = 0;
        return files;
    }

    synchronized List<Path> getFiles()
    {
        return List.copyOf(mChunks.keySet());
    }

    synchronized long getBytes()
    {
        return mBytes;
    }

    /**
     * Indicates if there's room for more
     * @param bytes to add, with those of the chunks being captured
     */
    synchronized boolean hasRoom(long bytes)
    {
        return mBytes + bytes <= mLimit;
    }

    /**
     * Writes a chunk to its file and releases its memory
     */
    void save(Path file) throws IOException
    {
        Samples samples = get(file);

        if(samples != null)
        {
            Files.createDirectories(file.getParent());
            WaveWriter writer = new WaveWriter(samples.getFormat(), file);

            try
            {
                writer.writeData(ByteBuffer.wrap(samples.data()).order(ByteOrder.LITTLE_ENDIAN));
            }
            finally
            {
                writer.close();
            }

            remove(file);
        }
    }
}
