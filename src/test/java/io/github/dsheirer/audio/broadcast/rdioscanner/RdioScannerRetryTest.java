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

package io.github.dsheirer.audio.broadcast.rdioscanner;

import com.sun.net.httpserver.HttpServer;
import io.github.dsheirer.alias.AliasModel;
import io.github.dsheirer.audio.broadcast.AudioRecording;
import io.github.dsheirer.identifier.IdentifierCollection;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests that {@link RdioScannerBroadcaster} uploads a call again after a failure that may be temporary.
 */
public class RdioScannerRetryTest
{
    @TempDir
    Path mDirectory;
    private HttpServer mServer;
    private RdioScannerBroadcaster mBroadcaster;
    private final AtomicInteger mUploads = new AtomicInteger();
    //Upload attempts that the server rejects before it accepts one, and the status it rejects them with
    private volatile int mRejections;
    private volatile int mRejectionStatus;

    @BeforeEach
    void start() throws IOException
    {
        mServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        mServer.createContext("/api/call-upload", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1);
            int status = 200;
            String response = "Call imported successfully.";

            if(body.contains("name=\"test\""))
            {
                status = 417;
                response = "Incomplete call data: no talkgroup";
            }
            else if(mUploads.incrementAndGet() <= mRejections)
            {
                status = mRejectionStatus;
                response = "rejected";
            }

            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        mServer.start();

        RdioScannerConfiguration configuration = new RdioScannerConfiguration();
        configuration.setHost("http://127.0.0.1:" + mServer.getAddress().getPort() + "/api/call-upload");
        configuration.setApiKey("key");
        configuration.setSystemID(1);
        mBroadcaster = new RdioScannerBroadcaster(configuration, null, null, new AliasModel());
    }

    @AfterEach
    void stop()
    {
        mBroadcaster.stop();
        mServer.stop(0);
    }

    private AudioRecording upload() throws Exception
    {
        Path path = Files.write(mDirectory.resolve("1_2_call.mp3"), new byte[]{1, 2, 3});
        AudioRecording recording = new AudioRecording(path, List.of(), new IdentifierCollection(),
            System.currentTimeMillis(), 1000);
        recording.addBroadcaster(mBroadcaster, "stream");
        mBroadcaster.start();
        mBroadcaster.receive(recording);
        return recording;
    }

    private static void awaitReleased(AudioRecording recording, long timeoutMs) throws InterruptedException
    {
        long deadline = System.currentTimeMillis() + timeoutMs;

        while(recording.hasPendingReplays() && System.currentTimeMillis() < deadline)
        {
            Thread.sleep(50);
        }

        assertFalse(recording.hasPendingReplays(), "the stream is done with the recording");
    }

    @Test
    void uploadsAgainAfterATemporaryRejection() throws Exception
    {
        mRejections = 1;
        mRejectionStatus = 401;
        AudioRecording recording = upload();
        awaitReleased(recording, 20_000);

        assertEquals(2, mUploads.get());
        assertEquals(1, mBroadcaster.getStreamedAudioCount());
        assertEquals(0, mBroadcaster.getAudioErrorCount());
    }

    @Test
    void doesNotRepeatAPermanentRejection() throws Exception
    {
        mRejections = 100;
        mRejectionStatus = 403;
        AudioRecording recording = upload();
        awaitReleased(recording, 10_000);

        assertEquals(1, mUploads.get());
        assertEquals(1, mBroadcaster.getAudioErrorCount());
        assertEquals(0, mBroadcaster.getAudioQueueSize());
    }

    @Test
    void givesUpAfterTheLastAttempt() throws Exception
    {
        mRejections = 100;
        mRejectionStatus = 500;
        AudioRecording recording = upload();
        awaitReleased(recording, 40_000);

        assertEquals(RdioScannerBroadcaster.MAX_UPLOAD_ATTEMPTS, mUploads.get());
        assertEquals(1, mBroadcaster.getAudioErrorCount());
        assertEquals(0, mBroadcaster.getAudioQueueSize());
    }

    @Test
    void retriesOnlyFailuresThatMayPass()
    {
        assertTrue(RdioScannerBroadcaster.isRetryable(0, new IOException("reset")));

        for(int status: List.of(401, 408, 429, 500, 502, 503))
        {
            assertTrue(RdioScannerBroadcaster.isRetryable(status, null), "status " + status);
        }

        for(int status: List.of(400, 403, 404, 413, 417))
        {
            assertFalse(RdioScannerBroadcaster.isRetryable(status, null), "status " + status);
        }
    }
}
