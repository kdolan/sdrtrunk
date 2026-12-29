/*
 * *****************************************************************************
 * Copyright (C) 2014-2025 Dennis Sheirer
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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.net.HttpHeaders;
import io.github.dsheirer.alias.Alias;
import io.github.dsheirer.alias.AliasList;
import io.github.dsheirer.alias.AliasModel;
import io.github.dsheirer.audio.UnitOffset;
import io.github.dsheirer.audio.broadcast.AbstractAudioBroadcaster;
import io.github.dsheirer.audio.broadcast.AudioRecording;
import io.github.dsheirer.audio.broadcast.BroadcastEvent;
import io.github.dsheirer.audio.broadcast.BroadcastState;
import io.github.dsheirer.audio.broadcast.activity.StreamStatus;
import io.github.dsheirer.audio.convert.InputAudioFormat;
import io.github.dsheirer.audio.convert.MP3Setting;
import io.github.dsheirer.gui.playlist.radioreference.RadioReferenceDecoder;
import io.github.dsheirer.identifier.Form;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.identifier.IdentifierClass;
import io.github.dsheirer.identifier.Role;
import io.github.dsheirer.identifier.alias.TalkerAliasIdentifier;
import io.github.dsheirer.identifier.configuration.ConfigurationLongIdentifier;
import io.github.dsheirer.identifier.patch.PatchGroup;
import io.github.dsheirer.identifier.patch.PatchGroupIdentifier;
import io.github.dsheirer.identifier.radio.RadioIdentifier;
import io.github.dsheirer.identifier.talkgroup.TalkgroupIdentifier;
import io.github.dsheirer.util.ThreadPool;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletionException;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Audio broadcaster to push completed audio recordings to the Rdio Scanner call upload API.
 *
 */
public class RdioScannerBroadcaster extends AbstractAudioBroadcaster<RdioScannerConfiguration>
{
    private final static Logger mLog = LoggerFactory.getLogger(RdioScannerBroadcaster.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final String ENCODING_TYPE_MP3 = "mp3";
    private static final String MULTIPART_TYPE = "multipart";
    private static final String DEFAULT_SUBTYPE = "form-data";
    private static final String MULTIPART_FORM_DATA = MULTIPART_TYPE + "/" + DEFAULT_SUBTYPE;
    private Queue<AudioRecording> mAudioRecordingQueue = new LinkedTransferQueue<>();
    private volatile ScheduledFuture<?> mAudioRecordingProcessorFuture;
    private HttpClient mHttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_2)
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(20))
        .build();
    private long mLastConnectionAttempt;
    private long mConnectionAttemptInterval = 5000; //Every 5 seconds
    /**
     * Upload attempts for one call.  After a failure the stream reconnects before the next attempt, so attempts are at
     * least a connection attempt interval apart.
     */
    static final int MAX_UPLOAD_ATTEMPTS = 4;
    private static final Duration UPLOAD_TIMEOUT = Duration.ofSeconds(60);
    //Failed attempts by recording.  By identity: recordings that start at the same time are equal to each other.
    private final Map<AudioRecording,Integer> mFailedAttempts = Collections.synchronizedMap(new IdentityHashMap<>());
    private AliasModel mAliasModel;

    /**
     * Constructs an instance of the broadcaster
     * @param config to use
     * @param aliasModel for access to aliases
     */
    public RdioScannerBroadcaster(RdioScannerConfiguration config, InputAudioFormat inputAudioFormat,
                                       MP3Setting mp3Setting, AliasModel aliasModel)
    {
        super(config);
        mAliasModel = aliasModel;
    }

    /**
     * Starts the audio recording processor thread
     */
    @Override
    public void start()
    {
        setBroadcastState(BroadcastState.CONNECTING);
        String response = testConnection(getBroadcastConfiguration());
        mLastConnectionAttempt = System.currentTimeMillis();

        /**
         * Rdio Scanner API does not currently expose a test method.
         */
        if(response != null && response.toLowerCase().startsWith("incomplete call data: no talkgroup"))
        {
            setBroadcastState(BroadcastState.CONNECTED);
        }
        else
        {
            mLog.error("Error connecting to " + getBroadcastConfiguration().getServiceName() +
                " server on startup [" + response + "]");
            setBroadcastState(BroadcastState.ERROR);
        }

        if(mAudioRecordingProcessorFuture == null)
        {
            mAudioRecordingProcessorFuture = ThreadPool.SCHEDULED.scheduleAtFixedRate(new AudioRecordingProcessor(),
                0, 500, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * Stops the audio recording processor thread
     */
    @Override
    public void stop()
    {
        if(mAudioRecordingProcessorFuture != null)
        {
            mAudioRecordingProcessorFuture.cancel(true);
            mAudioRecordingProcessorFuture = null;
            dispose();
            setBroadcastState(BroadcastState.DISCONNECTED);
        }
    }

    /**
     * Prepares for disposal
     */
    @Override
    public void dispose()
    {
        AudioRecording audioRecording = mAudioRecordingQueue.poll();

        while(audioRecording != null)
        {
            audioRecording.setStatus(this, StreamStatus.NOT_SENT, "The stream stopped before the call was uploaded");
            audioRecording = mAudioRecordingQueue.poll();
        }

        mFailedAttempts.clear();
    }

    /**
     * Indicates if this broadcaster continues to have successful connections to and transactions with the remote
     * server.  If there is a connectivity or other issue, the broadcast state is set to temporary error and
     * the audio processor thread will persistently invoke this method to attempt a reconnect.
     *
     * Rdio Scanner does not have a test API endpoint, so we look for the incomplete call response.
     */
    private boolean connected()
    {
        if(getBroadcastState() != BroadcastState.CONNECTED &&
            (System.currentTimeMillis() - mLastConnectionAttempt > mConnectionAttemptInterval))
        {
            setBroadcastState(BroadcastState.CONNECTING);

            String response = testConnection(getBroadcastConfiguration());
            mLastConnectionAttempt = System.currentTimeMillis();

            if(response != null && response.toLowerCase().startsWith("incomplete call data: no talkgroup"))
            {
                setBroadcastState(BroadcastState.CONNECTED);
            }
            else
            {
                setBroadcastState(BroadcastState.ERROR);
            }
        }

        return getBroadcastState() == BroadcastState.CONNECTED;
    }

    @Override
    public int getAudioQueueSize()
    {
        return mAudioRecordingQueue.size();
    }

    @Override
    public void receive(AudioRecording audioRecording)
    {
        //A telephone interconnect call has no talkgroup to upload it under
        if(audioRecording != null && !getBroadcastConfiguration().isIncludeTelephoneInterconnect() &&
            audioRecording.getIdentifierCollection().isTelephoneInterconnect())
        {
            audioRecording.setStatus(this, StreamStatus.SUPPRESSED, "Telephone interconnect call - Upload " +
                "Telephone Interconnect is off (stream settings)");
            return;
        }

        audioRecording.setStatus(this, StreamStatus.PENDING, getBroadcastState() != BroadcastState.CONNECTED ?
            "Waiting for the stream to connect (" + getBroadcastState() + ")" : null);
        mAudioRecordingQueue.offer(audioRecording);
        broadcast(new BroadcastEvent(this, BroadcastEvent.Event.BROADCASTER_QUEUE_CHANGE));
    }

    /**
     * Stream activity detail for a call that waited too long to be uploaded
     */
    private String getAgedOffDetail()
    {
        return "Waited longer than the maximum recording age of " +
            (getBroadcastConfiguration().getMaximumRecordingAge() / 1000) + " seconds (stream " + getBroadcastState() +
            ")";
    }

    /**
     * Indicates if the server's response to an upload says that the call was imported.  Rdio Scanner ends the message with
     * a period and other servers that accept the same API (e.g. FD Tone Notify) don't.  Without this, each call that they
     * accept counts as an error and holds the stream's following calls until it reconnects.
     */
    static boolean isImported(String response)
    {
        return response != null && response.toLowerCase().contains("call imported successfully");
    }

    /**
     * Indicates if a failed upload is worth another attempt: the server wasn't reached or didn't answer, is busy, or had
     * an internal error.  That includes 401, since FD Tone Notify can reject a valid API key when uploads overlap.  Any
     * other rejection would only be repeated.
     * @param statusCode of the response, ignored when there is a throwable
     * @param throwable from the exchange, or null
     */
    static boolean isRetryable(int statusCode, Throwable throwable)
    {
        return throwable != null || statusCode == 401 || statusCode == 408 || statusCode == 429 || statusCode >= 500;
    }

    /**
     * Handles a failed upload.  The call goes back in the queue, to be uploaded once the stream reconnects, until it runs
     * out of attempts.  The maximum recording age still applies while it waits.
     */
    private void uploadFailed(AudioRecording audioRecording, HttpResponse<String> response, Throwable throwable)
    {
        String description = describe(response, throwable);
        setBroadcastState(BroadcastState.TEMPORARY_BROADCAST_ERROR);

        if(mAudioRecordingProcessorFuture != null &&
            isRetryable(response != null ? response.statusCode() : 0, throwable))
        {
            int failed = mFailedAttempts.merge(audioRecording, 1, Integer::sum);

            if(failed < MAX_UPLOAD_ATTEMPTS)
            {
                mLog.warn(getBroadcastConfiguration().getServiceName() + " API file upload attempt " + failed + " of " +
                    MAX_UPLOAD_ATTEMPTS + " failed, will retry - " + description);
                audioRecording.setStatus(this, StreamStatus.PENDING, "Retrying after a failed upload: " + description);
                mAudioRecordingQueue.offer(audioRecording);
                broadcast(new BroadcastEvent(this, BroadcastEvent.Event.BROADCASTER_QUEUE_CHANGE));

                if(mAudioRecordingProcessorFuture == null)
                {
                    //The stream stopped while the call was being queued, so nothing else will release it
                    dispose();
                }

                return;
            }
        }

        mFailedAttempts.remove(audioRecording);
        audioRecording.setStatus(this, StreamStatus.ERROR, "Upload failed: " + description);
        mLog.error(getBroadcastConfiguration().getServiceName() + " API file upload fail " + description);
        incrementErrorAudioCount();
        broadcast(new BroadcastEvent(this, BroadcastEvent.Event.BROADCASTER_ERROR_COUNT_CHANGE));
    }

    /**
     * Describes a failed HTTP exchange: the status code and response, or the exception.
     */
    private static String describe(HttpResponse<String> response, Throwable throwable)
    {
        if(throwable != null)
        {
            Throwable cause = throwable instanceof CompletionException && throwable.getCause() != null ?
                throwable.getCause() : throwable;
            return cause.getClass().getSimpleName() + (cause.getMessage() != null ? " " + cause.getMessage() : "");
        }

        if(response != null)
        {
            String body = response.body() != null ? response.body().trim() : "";
            return "HTTP " + response.statusCode() + (body.isEmpty() ? "" : " " +
                (body.length() > 200 ? body.substring(0, 200) + "..." : body));
        }

        return "no response";
    }

    /**
     * Indicates if the audio recording is non-null and not too old, meaning that the age of the recording has not
     * exceeded the max age value indicated in the broadcast configuration.  Audio recordings that are too old will be
     * deleted to ensure that the in-memory queue size doesn't blow up.
     * @param audioRecording to test
     * @return true if the recording is valid
     */
    private boolean isValid(AudioRecording audioRecording)
    {
        return audioRecording != null && System.currentTimeMillis() - audioRecording.getStartTime() <=
            getBroadcastConfiguration().getMaximumRecordingAge();
    }

    /**
     * Processes any enqueued audio recordings. This method employs asynchronous
     * interaction with the server, so multiple audio recording uploads can occur simultaneously.
     */
    private void processRecordingQueue()
    {

        
        while(connected() && !mAudioRecordingQueue.isEmpty())
        {
            final AudioRecording audioRecording = mAudioRecordingQueue.poll();
            broadcast(new BroadcastEvent(this, BroadcastEvent.Event.BROADCASTER_QUEUE_CHANGE));

            if(!isValid(audioRecording))
            {
                if(audioRecording != null)
                {
                    mFailedAttempts.remove(audioRecording);
                    audioRecording.setStatus(this, StreamStatus.AGED_OFF, getAgedOffDetail());
                    incrementAgedOffAudioCount();
                    broadcast(new BroadcastEvent(this, BroadcastEvent.Event.BROADCASTER_AGED_OFF_COUNT_CHANGE));
                }
            }
            else if(audioRecording.getRecordingLength() <= 0)
            {
                audioRecording.setStatus(this, StreamStatus.NOT_SENT, "The call has no audio");
            }
            else
            {
                audioRecording.setStatus(this, StreamStatus.UPLOADING, null);
                float durationSeconds = (float)(audioRecording.getRecordingLength() / 1E3f);
                long timestampSeconds = (int)(audioRecording.getStartTime() / 1E3);
                String talkgroup = getTo(audioRecording);
                String radioId = getFrom(audioRecording);
                String sources = getUnits(audioRecording);
                mLog.info("[RDIO-UNITS] RdioScannerBroadcaster uploading call tg={} source={} sources={}",
                    talkgroup, radioId, sources);
                String talkerAlias = getTalkerAlias(audioRecording);
                Long frequency = getFrequency(audioRecording);
                String patches = getPatches(audioRecording);
                String talkgroupLabel = getTalkgroupLabel(audioRecording);
                String talkgroupGroup = getTalkgroupGroup(audioRecording);
                String systemLabel = getSystemLabel(audioRecording);
                String path = audioRecording.getPath().toString();
                // Remove TEMPORARY_STREAM_FILE_SUFFIX
                String audioName = path.substring(path.substring(0, path.lastIndexOf("_")).lastIndexOf("_") + 1);

                try
                {
                    byte[] audioBytes = null;

                    try
                    {
                        audioBytes = Files.readAllBytes(audioRecording.getPath());
                    }
                    catch(IOException e)
                    {
                        mLog.error(getBroadcastConfiguration().getServiceName() +
                            " API - audio recording file not found - ignoring upload");
                    }

                    if(audioBytes != null)
                    {

                        RdioScannerBuilder bodyBuilder = new RdioScannerBuilder();
                            bodyBuilder.addPart(FormField.KEY, getBroadcastConfiguration().getApiKey())
                            .addPart(FormField.SYSTEM, getBroadcastConfiguration().getSystemID())
                            .addAudioName(audioName)
                            .addFile(audioBytes)
                            .addPart(FormField.DATE_TIME, timestampSeconds)
                            .addPart(FormField.TALKGROUP_ID, talkgroup)
                            .addPart(FormField.SOURCE, radioId)
                            .addPart(FormField.FREQUENCY, frequency)
                            .addPart(FormField.TALKER_ALIAS, talkerAlias)
                            .addPart(FormField.TALKGROUP_LABEL, talkgroupLabel)
                            .addPart(FormField.TALKGROUP_GROUP, talkgroupGroup)
                            .addPart(FormField.SYSTEM_LABEL, systemLabel)
                            .addPart(FormField.PATCHES, patches)
                            .addPart(FormField.SOURCES, sources);

                        HttpRequest fileRequest = HttpRequest.newBuilder()
                            .uri(URI.create(getBroadcastConfiguration().getHost()))
                            .header(HttpHeaders.CONTENT_TYPE, MULTIPART_FORM_DATA + "; boundary=" + bodyBuilder.getBoundary())
                            .header(HttpHeaders.USER_AGENT, "sdrtrunk")
                            .timeout(UPLOAD_TIMEOUT)
                            .POST(bodyBuilder.build())
                            .build();

                        mHttpClient.sendAsync(fileRequest, HttpResponse.BodyHandlers.ofString())
                            .whenComplete((fileResponse, throwable1) -> {
                                if(throwable1 != null || fileResponse.statusCode() != 200)
                                {
                                    uploadFailed(audioRecording, fileResponse, throwable1);
                                }
                                else
                                {
                                    mFailedAttempts.remove(audioRecording);
                                    String fileResponseString = fileResponse.body();

                                    if(isImported(fileResponseString))
                                    {
                                        audioRecording.setStatus(RdioScannerBroadcaster.this, StreamStatus.SENT, null);
                                        incrementStreamedAudioCount();
                                        broadcast(new BroadcastEvent(RdioScannerBroadcaster.this,
                                            BroadcastEvent.Event.BROADCASTER_STREAMED_COUNT_CHANGE)); 
                                    }
                                    else if(fileResponseString.contains("duplicate call rejected"))
                                    {
                                        //Rdio Scanner is telling us to skip audio upload - someone already uploaded it
                                        audioRecording.setStatus(RdioScannerBroadcaster.this, StreamStatus.DUPLICATE,
                                            "The server rejected the call as a duplicate");
                                    }
                                    else
                                    {
                                        audioRecording.setStatus(RdioScannerBroadcaster.this, StreamStatus.ERROR,
                                            "Unexpected server response: " + describe(fileResponse, null));
                                        incrementErrorAudioCount();
                                        broadcast(new BroadcastEvent(RdioScannerBroadcaster.this,
                                            BroadcastEvent.Event.BROADCASTER_ERROR_COUNT_CHANGE));
                                        setBroadcastState(BroadcastState.TEMPORARY_BROADCAST_ERROR);
                                        mLog.error(getBroadcastConfiguration().getServiceName() + " API file upload fail " + describe(fileResponse, throwable1));
                                    }


                                }
                         
                            });
                    }
                    else
                    {
                        //Register an error for the file not found exception
                        mLog.error(getBroadcastConfiguration().getServiceName() + " API - upload file not found [" +
                            audioRecording.getPath().toString() + "]");
                        audioRecording.setStatus(RdioScannerBroadcaster.this, StreamStatus.ERROR,
                            "The temporary recording file is missing");
                        incrementErrorAudioCount();
                        broadcast(new BroadcastEvent(RdioScannerBroadcaster.this,
                            BroadcastEvent.Event.BROADCASTER_ERROR_COUNT_CHANGE));
                    }
                }
                catch(Exception e)
                {
                    mLog.error("Unknown Error", e);
                    audioRecording.setStatus(this, StreamStatus.ERROR, "Upload error: " + e);
                    setBroadcastState(BroadcastState.ERROR);
                    incrementErrorAudioCount();
                    broadcast(new BroadcastEvent(this, BroadcastEvent.Event.BROADCASTER_ERROR_COUNT_CHANGE));
                }
            }
        }

        //If we're not connected and there are recordings in the queue, check the recording at the head of the queue
        // and start age-off once the recordings become too old.  The recordings should be time ordered in the queue.
        AudioRecording audioRecording = mAudioRecordingQueue.peek();

        while(audioRecording != null)
        {
            if(isValid(audioRecording))
            {
                return;
            }
            else
            {
                //Remove the recording from the queue, remove a replay, and peek at the next recording in the queue
                mAudioRecordingQueue.poll();
                mFailedAttempts.remove(audioRecording);
                audioRecording.setStatus(this, StreamStatus.AGED_OFF, getAgedOffDetail());
                incrementAgedOffAudioCount();
                broadcast(new BroadcastEvent(this, BroadcastEvent.Event.BROADCASTER_AGED_OFF_COUNT_CHANGE));
                audioRecording = mAudioRecordingQueue.peek();
            }
        }
    }

    /**
     * Creates a frequency value from the audio recording identifier collection.
     */
    private static Long getFrequency(AudioRecording audioRecording)
    {
        Identifier identifier = audioRecording.getIdentifierCollection().getIdentifier(IdentifierClass.CONFIGURATION,
            Form.CHANNEL_FREQUENCY, Role.ANY);

        if(identifier instanceof ConfigurationLongIdentifier)
        {
            Long value = ((ConfigurationLongIdentifier)identifier).getValue();

            if(value != null)
            {
                return value;
            }
        }

        return Long.valueOf(0);
    }

    /**
     * Creates a formatted string with the first-detected FROM unit, or uses a default of zero(0).
     *
     * The unit timeline (when available) is the authoritative source for the first unit that keyed up, since the
     * identifier collection only retains the most recent FROM identifier.  Falls back to scanning the identifier
     * collection when no timeline was captured.
     */
    private static String getFrom(AudioRecording audioRecording)
    {
        List<UnitOffset> unitHistory = audioRecording.getUnitHistory();

        if(!unitHistory.isEmpty())
        {
            return unitHistory.get(0).radio().getValue().toString();
        }

        for(Identifier identifier: audioRecording.getIdentifierCollection().getIdentifiers(Role.FROM))
        {
            if(identifier instanceof RadioIdentifier)
            {
                return ((RadioIdentifier)identifier).getValue().toString();
            }
        }

        //A telephone interconnect call's radio has role ANY ("Source/Target Address")
        Identifier any = audioRecording.getIdentifierCollection().getIdentifier(IdentifierClass.USER, Form.RADIO, Role.ANY);

        if(any instanceof RadioIdentifier radioIdentifier)
        {
            return radioIdentifier.getValue().toString();
        }

        return "0";
    }

    /**
     * Creates the rdio-scanner 'sources' JSON array describing each source (FROM) unit-ID change throughout the call.
     * Each element is {src, pos} where src is the unit ID and pos is the offset in seconds from the start of the audio.
     *
     * @param audioRecording to build the sources array from
     * @return JSON array string, or null when no unit timeline is available (so the part is omitted from the upload)
     */
    private String getUnits(AudioRecording audioRecording)
    {
        return buildUnitsJson(audioRecording.getUnitHistory());
    }

    /**
     * Serializes a source-unit timeline into the rdio-scanner 'sources' JSON array.  Exposed (package-private) for unit
     * testing.
     *
     * The 'sources' field name and {src, pos} keys are what the rdio-scanner call-upload API consumes (verified against
     * server 6.6.3 and current); the newer 'units'/{id,offset} schema is NOT understood by 6.6.3, so the array must be
     * sent as 'sources'.  Each entry carries only {src, pos} - rdio-scanner resolves the displayed unit label from its
     * own configured unit database (keyed by unit id), so SDRTrunk alias names are intentionally not sent as a tag.
     *
     * @param unitHistory ordered timeline of source units with their offsets in seconds (may be null/empty)
     * @return JSON array string, or null when the timeline is empty
     */
    static String buildUnitsJson(List<UnitOffset> unitHistory)
    {
        if(unitHistory == null || unitHistory.isEmpty())
        {
            return null;
        }

        List<Map<String,Object>> sources = new ArrayList<>();

        for(UnitOffset unitOffset: unitHistory)
        {
            Map<String,Object> entry = new LinkedHashMap<>();
            entry.put("src", unitOffset.radio().getValue());
            entry.put("pos", unitOffset.offsetSeconds());
            sources.add(entry);
        }

        try
        {
            return OBJECT_MAPPER.writeValueAsString(sources);
        }
        catch(JsonProcessingException e)
        {
            mLog.error("Rdio Scanner API - error serializing sources array - omitting sources from upload", e);
            return null;
        }
    }

    private static String getTalkerAlias(AudioRecording audioRecording)
    {
        for(Identifier identifier: audioRecording.getIdentifierCollection().getIdentifiers(Role.FROM))
        {
            if(identifier instanceof TalkerAliasIdentifier)
            {
                TalkerAliasIdentifier talkerID = (TalkerAliasIdentifier)identifier;

                if(talkerID.isValid())
                {
                    return talkerID.getValue();
                }
            }
        }

        return "";
    }

    /**
     * Creates a formatted string with the TO identifiers or uses a default of zero (0)
     * 
     */
    private String getTo(AudioRecording audioRecording)
    {
        Identifier identifier = audioRecording.getIdentifierCollection().getToIdentifier();

        if(identifier != null)
        {
            AliasList aliasList = mAliasModel.getAliasList(audioRecording.getIdentifierCollection());

            if(aliasList != null)
            {
                List<Alias> aliases = aliasList.getAliases(identifier);

                //Check for 'Stream As Talkgroup' alias and use this instead of the decoded TO value.
                Optional<Alias> streamAs = aliases.stream().filter(alias -> alias.getStreamTalkgroupAlias() != null).findFirst();

                if(streamAs.isPresent())
                {
                    return String.valueOf(streamAs.get().getStreamTalkgroupAlias().getValue());
                }
            }

            if(identifier instanceof PatchGroupIdentifier patchGroupIdentifier)
            {
                return patchGroupIdentifier.getValue().getPatchGroup().getValue().toString();
            }
            else if(identifier instanceof TalkgroupIdentifier talkgroupIdentifier)
            {
                return String.valueOf(RadioReferenceDecoder.convertToRadioReferenceTalkgroup(talkgroupIdentifier.getValue(),
                        talkgroupIdentifier.getProtocol()));
            }
            else if(identifier instanceof RadioIdentifier radioIdentifier)
            {
                return radioIdentifier.getValue().toString();
            }
        }

        return "0";
    }

    /**
     * Creates a formatted string with the Talkgroup Label from the Audio Recording Alias
     * If this is a PatchGroup we return only the first label as the primary talkgroup label.
     * 
     */
    private String getTalkgroupLabel(AudioRecording audioRecording)
    {

        AliasList aliasList = mAliasModel.getAliasList(audioRecording.getIdentifierCollection());
        Identifier identifier = audioRecording.getIdentifierCollection().getToIdentifier();

        StringBuilder sb = new StringBuilder();
        if(identifier != null)
        {
            List<Alias> aliases = aliasList.getAliases(identifier);
            if(!aliases.isEmpty())
            {
                sb.append(aliases.get(0));
            }

        }
            
        return sb.toString();
    }

    /**
     * Creates a formatted string with the Talkgroup Group from the Audio Recording Alias
     * If this is a PatchGroup we return only the first group as the primary talkgroup group.
     * 
     */
    private String getTalkgroupGroup(AudioRecording audioRecording)
    {

        AliasList aliasList = mAliasModel.getAliasList(audioRecording.getIdentifierCollection());
        Identifier identifier = audioRecording.getIdentifierCollection().getToIdentifier();

        StringBuilder sb = new StringBuilder();
        if(identifier != null)
        {
            List<Alias> aliases = aliasList.getAliases(identifier);
            if(!aliases.isEmpty())
            {
                sb.append(aliases.get(0).getGroup());
            }
        }

        return sb.toString();
    }

    /**
     * Creates a formatted string with the System Label from the Audio Recording Alias
     * If this is a PatchGroup we return only the first sytem as the primary talkgroup system.
     * 
     */
    private String getSystemLabel(AudioRecording audioRecording)
    {
        List<Identifier> systems = audioRecording.getIdentifierCollection().getIdentifiers(Form.SYSTEM);

        StringBuilder sb = new StringBuilder();
        if(!systems.isEmpty())
        {
           sb.append(systems.get(0));
        }

        return sb.toString();
    }

    /**
     * Creates a formatted string with the patched talkgroups
     */
    public static String getPatches(AudioRecording audioRecording)
    {
        Identifier identifier = audioRecording.getIdentifierCollection().getToIdentifier();

        if(identifier instanceof PatchGroupIdentifier patchGroupIdentifier)
        {
            PatchGroup patchGroup = patchGroupIdentifier.getValue();

            StringBuilder sb = new StringBuilder();
            sb.append("[");
            
            sb.append(patchGroup.getPatchGroup().getValue().toString());
            
            for(TalkgroupIdentifier patched: patchGroup.getPatchedTalkgroupIdentifiers())
            {
                sb.append(",").append(patched.getValue());
            }

            for(RadioIdentifier patched: patchGroup.getPatchedRadioIdentifiers())
            {
                sb.append(",").append(patched.getValue());
            }
            
            sb.append("]");
            return sb.toString();
        }

        return "[]";
    }

    /**
     * Tests both the connection and configuration against the RdioScanner Call API service
     * @param configuration containing API key and system id
     * @return error string or null if test is successful
     */
    public static String testConnection(RdioScannerConfiguration configuration)
    {
        HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20))
            .build();

        RdioScannerBuilder bodyBuilder = new RdioScannerBuilder();
        bodyBuilder.addPart(FormField.KEY, configuration.getApiKey())
            .addPart(FormField.SYSTEM, configuration.getSystemID())
            .addPart(FormField.TEST, 1);

        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(configuration.getHost()))
            .header(HttpHeaders.CONTENT_TYPE, MULTIPART_FORM_DATA + "; boundary=" + bodyBuilder.getBoundary())
            .header(HttpHeaders.USER_AGENT, "sdrtrunk")
            .header(HttpHeaders.ACCEPT, "*/*")
            .POST(bodyBuilder.build())
            .build();

        HttpResponse.BodyHandler<String> responseHandler = HttpResponse.BodyHandlers.ofString();

        try
        {
            HttpResponse<String> response = httpClient.send(request, responseHandler);
            String responseBody = response.body();
            return (responseBody != null ? responseBody : "(no response)") + " Status Code:" + response.statusCode();
        }
        catch(Exception e)
        {
            return e.getLocalizedMessage();
        }
    }

    public class AudioRecordingProcessor implements Runnable
    {
        @Override
        public void run()
        {
            try
            {
                processRecordingQueue();
            }
            catch(Throwable t)
            {
                //Otherwise the scheduler ends this task, and the stream uploads nothing until it's restarted
                mLog.error("Error processing the Rdio Scanner upload queue", t);
            }
        }
    }

    public static void main(String[] args)
    {
        mLog.debug("Starting ...");

        RdioScannerConfiguration config = new RdioScannerConfiguration();
        config.setHost("https://api.RdioScanner.com/call-upload-dev");
        config.setApiKey("c33aae37-8572-11ea-bd8b-0ecc8ab9ccec");
        config.setSystemID(11);

        String response = testConnection(config);

        if(response == null)
        {
            mLog.debug("Test Successful!");
        }
        else
        {
            if(response.contains("1 Invalid-API-Key"))
            {
                mLog.error("Invalid API Key");
            }
            else if(response.contains("1 API-Key-Access-Denied"))
            {
                mLog.error("System ID not valid for API Key");
            }
            else
            {
                mLog.debug("Response: " + response);
            }
        }

        mLog.debug("Finished!");
    }
}
