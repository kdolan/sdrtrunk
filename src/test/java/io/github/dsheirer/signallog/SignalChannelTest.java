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

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.dsheirer.alias.AliasModel;
import io.github.dsheirer.audio.AudioSegment;
import io.github.dsheirer.controller.channel.Channel;
import io.github.dsheirer.controller.channel.ChannelModel;
import io.github.dsheirer.controller.channel.ChannelProcessingManager;
import io.github.dsheirer.controller.channel.map.ChannelMapModel;
import io.github.dsheirer.module.decode.nbfm.DecodeConfigNBFM;
import io.github.dsheirer.module.decode.p25.phase1.DecodeConfigP25Phase1;
import io.github.dsheirer.module.survey.RetuningTuner;
import io.github.dsheirer.record.RecorderType;
import io.github.dsheirer.settings.Settings;
import io.github.dsheirer.source.config.SourceConfigTuner;
import io.github.dsheirer.web.playlist.PlaylistConfig.ChannelConfig;
import io.github.dsheirer.web.playlist.PlaylistService;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import javafx.application.Platform;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Channels created from logged signals
 */
class SignalChannelTest
{
    private static final int RATE = 1_000_000;
    private static final long FREQUENCY = 153_995_000;

    @BeforeAll
    static void startToolkit()
    {
        try
        {
            Platform.startup(() -> {});
        }
        catch(IllegalStateException e)
        {
            //Another test started it
        }
    }

    private static SignalChannel create(String protocol, String code, double bandwidth, long frequency)
    {
        SignalIdentity identity = new SignalIdentity(protocol + "|" + code, code, protocol, null, null, 1.0, Map.of(),
            List.of(), 0, 0, 1);
        return SignalChannel.create(new LoggedSignal(1, frequency, bandwidth, 0, 0, 5, 1, 1, 40.0, 1, null, null, false,
            List.of(identity)), identity, frequency);
    }

    private static long frequency(SignalChannel channel)
    {
        return ((SourceConfigTuner)channel.channel().getSourceConfiguration()).getFrequency();
    }

    @Test
    void channelIsSetUpForWhatWasHeard()
    {
        SignalChannel tone = create("Analog FM", "CTCSS 136.5", 9_000, 153_995_090);
        assertEquals(FREQUENCY, frequency(tone), "A channel frequency, not the measured one");
        assertEquals("CTCSS 136.5", tone.filter());
        assertTrue(tone.channel().getRecordConfiguration().contains(RecorderType.AUDIO));
        assertFalse(tone.channel().isAutoStart());
        DecodeConfigNBFM fm = (DecodeConfigNBFM)tone.channel().getDecodeConfiguration();
        assertEquals(136.5f, fm.getSquelchDecoders().getFirst().getCTCSSCode().getFrequency());

        SignalChannel digital = create("Analog FM", "DCS 263", 9_000, 151_730_000);
        assertEquals("DCS 263", digital.filter());
        assertNotNull(((DecodeConfigNBFM)digital.channel().getDecodeConfiguration()).getSquelchDecoders().getFirst()
            .getDCSCode());

        SignalChannel p25 = create("P25 Phase 1 C4FM", "NAC 237", 11_000, 156_180_000);
        assertNull(p25.filter());
        assertEquals(0x237, ((DecodeConfigP25Phase1)p25.channel().getDecodeConfiguration()).getConfiguredNAC());

        assertNull(create("Analog FM", null, 9_000, 162_400_000).filter());
        assertNotNull(create("DMR", "Color Code DCC:1", 9_000, 152_870_000));
        assertNull(create("No such protocol", null, 9_000, 152_870_000), "No decoder");
    }

    /**
     * Test: the web page changes the channel's configuration and adds it to the playlist
     */
    @Test
    void channelIsAddedToThePlaylist()
    {
        ChannelConfig draft = ChannelConfig.of(create("Analog FM", "CTCSS 136.5", 9_000, FREQUENCY).channel());
        assertEquals(1, draft.decode().path("squelchDecoder").size(), draft.decode().toString());
        PlaylistService service = new PlaylistService(new ChannelModel(new AliasModel()), new AliasModel(), null);
        ChannelConfig added = service.createChannel(draft).value();
        assertNotNull(added.id());
        assertEquals(draft.decode(), added.decode());
        assertEquals("AUDIO", added.record().get("recorder").get(0).asText());
        ((ObjectNode)draft.decode()).putArray("squelchDecoder");
        ((ObjectNode)draft.record()).putArray("recorder");
        added = service.createChannel(draft).value();
        assertFalse(added.decode().toString().contains("CTCSS"), added.decode().toString());
        assertEquals(0, added.record().get("recorder").size());
    }

    /**
     * Seconds of FM voice with a tone, on a frequency that a P25 channel already decodes
     */
    private static List<AudioSegment> listen(double tone) throws Exception
    {
        RetuningTuner tuner = new RetuningTuner(RATE, FREQUENCY - 100_000, (center, position, samples) -> {
            for(int x = 0; x < samples.length / 2; x++)
            {
                double time = (double)(position + x) / RATE;
                double angle = 2.0 * Math.PI * ((double)(FREQUENCY - center) / RATE * (position + x) % 1.0) +
                    2.0 * Math.sin(2.0 * Math.PI * 1000 * time) + 600 / tone * Math.sin(2.0 * Math.PI * tone * time);
                samples[2 * x] = (float)(0.1 * Math.cos(angle));
                samples[2 * x + 1] = (float)(0.1 * Math.sin(angle));
            }
        });
        ChannelProcessingManager manager = new ChannelProcessingManager(new ChannelMapModel(), null,
            (config, specification, thread) -> tuner.getChannelSourceManager().getSource(((SourceConfigTuner)config)
                .getTunerChannel(specification.getBandwidth()), specification, thread), new AliasModel(), new Settings());
        List<AudioSegment> segments = new CopyOnWriteArrayList<>();
        manager.addAudioSegmentListener(segments::add);

        try
        {
            tuner.start();
            Channel p25 = create("P25 Phase 1 C4FM", "NAC 827", 11_000, FREQUENCY).channel();
            p25.setName("Digital");
            manager.start(p25);
            Channel analog = create("Analog FM", "CTCSS 136.5", 9_000, FREQUENCY).channel();
            analog.setName("Analog");
            manager.start(analog);
            assertEquals(2, manager.getProcessingChannels().size(), "Both decode the frequency");
            Thread.sleep(5_000);
        }
        finally
        {
            manager.shutdown();
            tuner.stop();
        }

        return segments;
    }

    @Test
    void analogUserIsHeardBesideTheDigitalChannel() throws Exception
    {
        List<AudioSegment> segments = listen(136.5);
        assertFalse(segments.isEmpty(), "Heard");
        assertTrue(segments.stream().allMatch(AudioSegment::isRecordAudio), "Recorded without an alias");
        assertTrue(segments.stream().anyMatch(AudioSegment::hasAudio));
    }

    @Test
    void otherTonesStaySilent() throws Exception
    {
        assertTrue(listen(210.7).stream().noneMatch(AudioSegment::hasAudio));
    }
}
