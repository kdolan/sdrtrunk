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

import com.sun.net.httpserver.HttpServer;
import io.github.dsheirer.alias.AliasModel;
import io.github.dsheirer.audio.broadcast.broadcastify.BroadcastifyCallBroadcaster;
import io.github.dsheirer.audio.broadcast.broadcastify.BroadcastifyCallConfiguration;
import io.github.dsheirer.audio.broadcast.openmhz.OpenMHzBroadcaster;
import io.github.dsheirer.audio.broadcast.openmhz.OpenMHzConfiguration;
import io.github.dsheirer.identifier.IdentifierCollection;
import io.github.dsheirer.identifier.configuration.AliasListConfigurationIdentifier;
import io.github.dsheirer.identifier.configuration.FrequencyConfigurationIdentifier;
import io.github.dsheirer.module.decode.p25.identifier.talkgroup.APCO25Talkgroup;
import io.github.dsheirer.playlist.PlaylistCodec;
import io.github.dsheirer.playlist.PlaylistV2;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the talkgroup that a stream uploads each channel frequency as.
 */
public class FrequencyTalkgroupsTest
{
    private static final String LIST = "153.995=1, 151.01=13;155.8875=7";
    private static final long DERRY_PD = 151_010_000L;

    @TempDir
    Path mDirectory;

    private AudioRecording recording(long frequency) throws Exception
    {
        Path path = Files.write(mDirectory.resolve("1_2_call.mp3"), new byte[]{1, 2, 3});
        return new AudioRecording(path, List.of(), new IdentifierCollection(List.of(
            AliasListConfigurationIdentifier.create("list"), FrequencyConfigurationIdentifier.create(frequency),
            APCO25Talkgroup.create(1))),
            System.currentTimeMillis(), 1000);
    }

    @Test
    void usesTheTalkgroupOfTheChannelFrequency() throws Exception
    {
        assertEquals(1, FrequencyTalkgroups.getTalkgroup(LIST, recording(153_995_000L)));
        assertEquals(13, FrequencyTalkgroups.getTalkgroup(LIST, recording(DERRY_PD)));
        assertEquals(7, FrequencyTalkgroups.getTalkgroup(LIST, recording(155_887_500L)));
        assertNull(FrequencyTalkgroups.getSuppressedReason(LIST, recording(DERRY_PD)));
    }

    @Test
    void unlistedFrequencyIsNotUploaded() throws Exception
    {
        assertNull(FrequencyTalkgroups.getTalkgroup(LIST, recording(154_130_000L)));
        assertNotNull(FrequencyTalkgroups.getSuppressedReason(LIST, recording(154_130_000L)));
    }

    @Test
    void emptyListChangesNothing() throws Exception
    {
        for(String empty: new String[]{null, "", "  \n"})
        {
            assertNull(FrequencyTalkgroups.getTalkgroup(empty, recording(DERRY_PD)));
            assertNull(FrequencyTalkgroups.getSuppressedReason(empty, recording(DERRY_PD)));
        }
    }

    @Test
    void rejectsMistakes() throws Exception
    {
        for(String text: List.of("155.8875=7, 151.01=13, 155.88750=10", "153.995", "153.995=", "153.995=0", "x=1",
            "153.995=1=2", "153995000=1", "-1=1", "153.9950001=1"))
        {
            assertThrows(IllegalArgumentException.class, () -> FrequencyTalkgroups.parse(text), text);
        }

        //A list that isn't valid must not upload calls under the wrong talkgroup
        assertNotNull(FrequencyTalkgroups.getSuppressedReason("151.01=13, 151.01=14", recording(DERRY_PD)));
    }

    @Test
    void savedWithThePlaylistOnlyWhenSet() throws Exception
    {
        BroadcastifyCallConfiguration calls = new BroadcastifyCallConfiguration();
        calls.setName("calls");
        calls.setFrequencyTalkgroups(LIST);
        OpenMHzConfiguration openMHz = new OpenMHzConfiguration();
        openMHz.setName("openmhz");
        PlaylistV2 playlist = new PlaylistV2();
        playlist.getBroadcastConfigurations().addAll(List.of(calls, openMHz));
        Path file = mDirectory.resolve("playlist.xml");
        PlaylistCodec.writeFile(playlist, file);

        assertEquals(1, Files.readString(file).split("frequency_talkgroups=", -1).length - 1);
        List<BroadcastConfiguration> restored = PlaylistCodec.readFile(file).getBroadcastConfigurations();
        assertEquals(LIST, ((BroadcastifyCallConfiguration)restored.get(0)).getFrequencyTalkgroups());
        assertNull(((OpenMHzConfiguration)restored.get(1)).getFrequencyTalkgroups());
        assertEquals(LIST, ((BroadcastifyCallConfiguration)calls.copyOf()).getFrequencyTalkgroups());
    }

    @Test
    void eachStreamUploadsItsOwnTalkgroup() throws Exception
    {
        BlockingQueue<String> uploads = new LinkedBlockingQueue<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1);
            Matcher matcher = Pattern.compile("name=\"(?:tg|talkgroup_num)\"\\s+(\\d+)").matcher(body);

            if(matcher.find())
            {
                uploads.add(exchange.getRequestURI().getPath() + " " + matcher.group(1));
            }

            byte[] response = "OK".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        String host = "http://127.0.0.1:" + server.getAddress().getPort();

        BroadcastifyCallConfiguration calls = new BroadcastifyCallConfiguration();
        calls.setHost(host + "/call-upload-dev");
        calls.setApiKey("key");
        calls.setSystemID(1);
        calls.setFrequencyTalkgroups("151.01=13");
        OpenMHzConfiguration openMHz = new OpenMHzConfiguration();
        openMHz.setHost(host);
        openMHz.setApiKey("key");
        openMHz.setSystemName("test");
        openMHz.setFrequencyTalkgroups("151.01=19");

        for(AbstractAudioBroadcaster<?> broadcaster: List.of(
            new BroadcastifyCallBroadcaster(calls, null, null, new AliasModel()),
            new OpenMHzBroadcaster(openMHz, null, null, new AliasModel())))
        {
            try
            {
                broadcaster.start();
                AudioRecording unlisted = recording(154_130_000L);
                unlisted.addBroadcaster(broadcaster, "stream");
                broadcaster.receive(unlisted);
                assertFalse(unlisted.hasPendingReplays(), "an unlisted frequency is released without an upload");

                AudioRecording listed = recording(DERRY_PD);
                listed.addBroadcaster(broadcaster, "stream");
                broadcaster.receive(listed);
                String upload = uploads.poll(20, TimeUnit.SECONDS);
                assertNotNull(upload, broadcaster.getClass().getSimpleName() + " " + broadcaster.getBroadcastState());
                assertTrue(upload.endsWith(broadcaster instanceof OpenMHzBroadcaster ? " 19" : " 13"), upload);
            }
            finally
            {
                broadcaster.stop();
            }
        }

        server.stop(0);
        assertTrue(uploads.isEmpty(), "only the listed frequency was uploaded: " + uploads);
    }
}
