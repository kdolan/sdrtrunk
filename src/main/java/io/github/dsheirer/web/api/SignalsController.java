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

package io.github.dsheirer.web.api;

import io.github.dsheirer.module.survey.SurveyReference;
import io.github.dsheirer.service.radioreference.FrequencyCandidate;
import io.github.dsheirer.signallog.LoggedSignal;
import io.github.dsheirer.signallog.SignalChannel;
import io.github.dsheirer.signallog.SignalIdentity;
import io.github.dsheirer.signallog.SignalLogConfiguration;
import io.github.dsheirer.signallog.SignalLogService;
import io.github.dsheirer.signallog.SignalQuality;
import io.github.dsheirer.signallog.SignalReference;
import io.github.dsheirer.web.account.AccountService;
import io.github.dsheirer.web.auth.AccessManager;
import io.github.dsheirer.web.auth.Permission;
import io.github.dsheirer.web.playlist.PlaylistConfig;
import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.sql.SQLException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static io.github.dsheirer.web.api.ApiSupport.API_V1;

/**
 * Signals that the signal log found: /api/v1/signals
 */
public class SignalsController
{
    private static final int MAX_LABEL = 200;
    private static final int MAX_NOTES = 4000;
    private static final long ACTIVITY_MILLIS = 30L * 24 * 60 * 60 * 1000;

    private final Supplier<SignalLogService> mSignalLog;
    private final AccountService mAccountService;

    /**
     * Constructs an instance
     * @param signalLog supplies the signal log, or null when it isn't available
     * @param accountService for the audit log
     */
    public SignalsController(Supplier<SignalLogService> signalLog, AccountService accountService)
    {
        mSignalLog = signalLog;
        mAccountService = accountService;
    }

    public void register(RoutesConfig routes)
    {
        routes.get(API_V1 + "/signals", this::list, Permission.EVENTS_READ);
        routes.get(API_V1 + "/signals/status", this::getStatus, Permission.EVENTS_READ);
        routes.get(API_V1 + "/signals/settings", this::getSettings, Permission.CONFIG_READ);
        routes.put(API_V1 + "/signals/settings", this::setSettings, Permission.CONFIG_WRITE);
        routes.get(API_V1 + "/signals/{id}", this::get, Permission.EVENTS_READ);
        routes.put(API_V1 + "/signals/{id}", this::annotate, Permission.PLAYLIST_WRITE);
        routes.get(API_V1 + "/signals/{id}/channels", this::getChannels, Permission.PLAYLIST_WRITE);
    }

    private SignalLogService signalLog()
    {
        SignalLogService signalLog = mSignalLog.get();

        if(signalLog == null)
        {
            throw ApiException.unavailable("The signal log isn't available");
        }

        return signalLog;
    }

    private static ApiException databaseError(SQLException e)
    {
        return ApiException.unavailable("The signal log database isn't available: " + e.getMessage());
    }

    @OpenApi(path = API_V1 + "/signals", methods = HttpMethod.GET, tags = "Signals",
        summary = "Signals that the signal log found, in frequency order",
        queryParams = @OpenApiParam(name = "all", type = Boolean.class,
            description = "Include the signals that aren't identified, doubtful identifications, and hidden signals"),
        responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = SignalsView.class)))
    private void list(Context ctx)
    {
        boolean all = Boolean.parseBoolean(ctx.queryParam("all"));

        try
        {
            List<LoggedSignal> logged = signalLog().getStore().list();
            Map<Long,SignalQuality> qualities = signalLog().assess(logged);
            Map<Long,long[]> hours = signalLog().getStore().getDailyActivity(System.currentTimeMillis() - ACTIVITY_MILLIS,
                ZoneId.systemDefault());
            List<SignalView> signals = new ArrayList<>();
            int unidentified = 0;
            int doubtful = 0;
            int hidden = 0;

            for(LoggedSignal signal: logged)
            {
                SignalQuality quality = qualities.get(signal.id());

                if(signal.ignored())
                {
                    hidden++;
                }
                else if(quality.level() == SignalQuality.Level.UNIDENTIFIED)
                {
                    unidentified++;
                }
                else if(quality.level() == SignalQuality.Level.DOUBTFUL)
                {
                    doubtful++;
                }

                if(all || quality.level() == SignalQuality.Level.RELIABLE && !signal.ignored())
                {
                    signals.add(view(signal, quality, hours.get(signal.id()), null));
                }
            }

            ctx.json(new SignalsView(signals, signalLog().isReferenceAvailable(), unidentified, doubtful, hidden));
        }
        catch(SQLException e)
        {
            throw databaseError(e);
        }
    }

    @OpenApi(path = API_V1 + "/signals/{id}", methods = HttpMethod.GET, tags = "Signals",
        summary = "One signal, with its activity by hour for the last 30 days",
        pathParams = @OpenApiParam(name = "id", type = Long.class, required = true),
        responses = {
            @OpenApiResponse(status = "200", content = @OpenApiContent(from = SignalView.class)),
            @OpenApiResponse(status = "404")
        })
    private void get(Context ctx)
    {
        ctx.json(find(ApiSupport.getIdParam(ctx, "id")));
    }

    private SignalView find(long id)
    {
        try
        {
            LoggedSignal signal = signalLog().getStore().get(id);

            //Read again with the others, which its quality depends on
            if(signal == null)
            {
                throw ApiException.notFound("No signal " + id);
            }

            SignalQuality quality = signalLog().assess(signalLog().getStore().list()).get(id);
            return view(signal, quality, null, signalLog().getStore().getActivity(id,
                System.currentTimeMillis() - ACTIVITY_MILLIS));
        }
        catch(SQLException e)
        {
            throw databaseError(e);
        }
    }

    @OpenApi(path = API_V1 + "/signals/{id}", methods = HttpMethod.PUT, tags = "Signals",
        summary = "Name a signal, add notes to it, or hide it",
        pathParams = @OpenApiParam(name = "id", type = Long.class, required = true),
        requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = SignalAnnotationRequest.class),
            required = true),
        responses = {
            @OpenApiResponse(status = "200", content = @OpenApiContent(from = SignalView.class)),
            @OpenApiResponse(status = "404")
        })
    private void annotate(Context ctx)
    {
        long id = ApiSupport.getIdParam(ctx, "id");
        SignalAnnotationRequest request = ApiSupport.body(ctx, SignalAnnotationRequest.class);

        try
        {
            if(!signalLog().getStore().annotate(id, text("label", request.label(), MAX_LABEL),
                text("notes", request.notes(), MAX_NOTES), request.ignored()))
            {
                throw ApiException.notFound("No signal " + id);
            }
        }
        catch(SQLException e)
        {
            throw databaseError(e);
        }

        ctx.json(find(id));
    }

    @OpenApi(path = API_V1 + "/signals/{id}/channels", methods = HttpMethod.GET, tags = "Signals",
        summary = "Channels that decode the signal's users, to create with POST /channels",
        pathParams = @OpenApiParam(name = "id", type = Long.class, required = true),
        responses = {
            @OpenApiResponse(status = "200", content = @OpenApiContent(from = SignalChannelView[].class)),
            @OpenApiResponse(status = "404")
        })
    private void getChannels(Context ctx)
    {
        long id = ApiSupport.getIdParam(ctx, "id");

        try
        {
            LoggedSignal signal = signalLog().getStore().get(id);

            if(signal == null)
            {
                throw ApiException.notFound("No signal " + id);
            }

            List<SignalChannelView> channels = new ArrayList<>();

            for(SignalIdentity identity: signal.identities())
            {
                SignalChannel channel = SignalChannel.create(signal, identity, getChannelFrequency(signal));

                if(channel != null)
                {
                    channels.add(new SignalChannelView(identity.protocol(), identity.code(), channel.filter(),
                        PlaylistConfig.ChannelConfig.of(channel.channel())));
                }
            }

            ctx.json(channels);
        }
        catch(SQLException e)
        {
            throw databaseError(e);
        }
    }

    private static String text(String field, String value, int maximum)
    {
        if(value == null || value.isBlank())
        {
            return null;
        }

        String text = value.trim();

        if(text.length() > maximum)
        {
            throw ApiException.invalid(field, "must be " + maximum + " characters or fewer");
        }

        return text;
    }

    @OpenApi(path = API_V1 + "/signals/status", methods = HttpMethod.GET, tags = "Signals",
        summary = "What the signal log is doing",
        responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = SignalLogStatusView.class)))
    private void getStatus(Context ctx)
    {
        SignalLogService.Status status = signalLog().getStatus();
        ctx.json(new SignalLogStatusView(status.state().name(), status.message(), status.tuner(), status.since(),
            signalLog().isReferenceAvailable()));
    }

    @OpenApi(path = API_V1 + "/signals/settings", methods = HttpMethod.GET, tags = "Signals",
        summary = "Settings of the signal log, and the tuners that it can use",
        responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = SignalLogSettingsView.class)))
    private void getSettings(Context ctx)
    {
        ctx.json(new SignalLogSettingsView(signalLog().getConfiguration(), signalLog().getTuners()));
    }

    @OpenApi(path = API_V1 + "/signals/settings", methods = HttpMethod.PUT, tags = "Signals",
        summary = "Change the settings of the signal log, which starts, stops or restarts to match",
        requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = SignalLogConfiguration.class),
            required = true),
        responses = {
            @OpenApiResponse(status = "200", content = @OpenApiContent(from = SignalLogSettingsView.class)),
            @OpenApiResponse(status = "400", description = "The settings aren't valid")
        })
    private void setSettings(Context ctx)
    {
        SignalLogConfiguration configuration = ApiSupport.body(ctx, SignalLogConfiguration.class);

        try
        {
            signalLog().configure(configuration);
        }
        catch(IllegalArgumentException iae)
        {
            throw ApiException.badRequest(iae.getMessage());
        }

        mAccountService.audit(AccessManager.principal(ctx).username(), "signals.settings", configuration.tuner(), true,
            ctx.ip(), configuration.enabled() ? "Signal log on" : "Signal log off");
        getSettings(ctx);
    }

    /**
     * @param quality of the signal, or null when it was removed meanwhile
     * @param daily activity by hour of the day, or null
     * @param activity by hour, or null
     */
    private SignalView view(LoggedSignal signal, SignalQuality quality, long[] daily, Map<Long,Long> activity)
    {
        List<SignalUserView> users = new ArrayList<>();

        for(SignalIdentity identity: signal.identities())
        {
            users.add(new SignalUserView(identity.protocol(), identity.code(), identity.channelType(),
                identity.vendors(), identity.confidence(), identity.details(), identity.signaling(),
                identity.firstSeen(), identity.lastSeen(), identity.times(), SignalQuality.isDoubtful(identity, signal),
                SignalListingView.of(signalLog().compare(signal.frequency(), identity))));
        }

        //The user that the signal is known by comes first: one that agrees with a listing, or else that was heard most
        users.sort(Comparator.comparing(SignalUserView::doubtful)
            .thenComparing(user -> user.listing() == null || !"MATCH".equals(user.listing().status()))
            .thenComparing(Comparator.comparingInt(SignalUserView::times).reversed()));
        //A signal that isn't identified can still be listed
        SignalListingView listing = users.isEmpty() ?
            SignalListingView.of(signalLog().compare(signal.frequency(), null)) : null;
        long frequency = getChannelFrequency(signal);
        List<SignalHourView> hours = activity == null ? null : activity.entrySet().stream()
            .map(hour -> new SignalHourView(hour.getKey(), hour.getValue())).toList();
        return new SignalView(signal.id(), frequency, signal.frequency(), Math.round(signal.bandwidth()),
            signal.firstSeen(), signal.lastSeen(), signal.observations(), signal.activeMillis(),
            signal.observedMillis(), signal.peakSnrDb(), signal.sessions(), signal.isConfirmed(), signal.label(),
            signal.notes(), signal.ignored(), users, listing, signalLog().getMonitoredChannels(frequency),
            quality != null ? quality.level().name() : SignalQuality.Level.UNIDENTIFIED.name(),
            quality != null ? quality.reason() : null, quality != null ? quality.related() : null, daily, hours);
    }

    /**
     * Frequency of the signal's channel: the listed frequency when the signal's code proves which listing it is, since
     * a strong signal can be measured slightly off its channel, or else the measured frequency.
     */
    private long getChannelFrequency(LoggedSignal signal)
    {
        if(!signal.identities().isEmpty())
        {
            SurveyReference.Comparison comparison = signalLog().compare(signal.frequency(),
                signal.identities().getFirst());

            if(comparison != null && comparison.status() == SurveyReference.Status.MATCH &&
                SignalReference.agreesOnCode(comparison))
            {
                return comparison.candidate().frequencyHz();
            }
        }

        return signal.frequency();
    }

    /**
     * @param signals in frequency order
     * @param referenceAvailable false when the radio reference listings can't be looked up, so nothing shows as listed
     * @param unidentified count of signals that aren't identified
     * @param doubtful count of signals whose identification is probably wrong
     * @param hidden count of signals that the user hid
     */
    public record SignalsView(List<SignalView> signals, boolean referenceAvailable, int unidentified, int doubtful,
                              int hidden) {}

    /**
     * @param frequency of the signal's channel in Hertz
     * @param measuredFrequency in Hertz
     * @param activeMs time on the air while the signal log listened
     * @param observedMs time that the signal log listened to the frequency, since it first heard the signal
     * @param confirmed false for a detection heard only once or twice, which may be noise
     * @param users of the frequency that were identified, the one that it's known by first
     * @param listing in radio reference of a signal that wasn't identified, or null
     * @param channels auto-start channels of the playlist on the frequency
     * @param quality RELIABLE, DOUBTFUL (identified, but probably wrongly) or UNIDENTIFIED
     * @param doubt why it isn't reliable, or null
     * @param relatedFrequency in Hertz of the stronger signal that this one may come from, or null
     * @param daily milliseconds on the air by hour of the day in the last 30 days, only in the list
     * @param activity by hour, only for a single signal
     */
    public record SignalView(long id, long frequency, long measuredFrequency, long bandwidth, long firstSeen,
                             long lastSeen, long observations, long activeMs, long observedMs, Double peakSnrDb,
                             int sessions, boolean confirmed, String label, String notes, boolean ignored,
                             List<SignalUserView> users, SignalListingView listing, List<String> channels,
                             String quality, String doubt, Long relatedFrequency, long[] daily,
                             List<SignalHourView> activity) {}

    /**
     * One user of a frequency
     * @param code that sets the user apart, e.g. a NAC or tone
     * @param times that the user was identified
     * @param doubtful true when the identification is probably wrong
     * @param listing in radio reference that agrees best, or null when the listings can't be looked up
     */
    public record SignalUserView(String protocol, String code, String channelType, String vendors, double confidence,
                                 Map<String,String> details, List<String> signaling, long firstSeen, long lastSeen,
                                 int times, boolean doubtful, SignalListingView listing) {}

    /**
     * Comparison with radio reference
     * @param status MATCH, PARTIAL, MISMATCH, LISTED (the signal wasn't identified) or NOT_LISTED
     * @param agreements what the signal and the listing agree on
     * @param differences where they differ
     */
    public record SignalListingView(String status, String title, String alphaTag, String mode, String tone, String use,
                                    String source, Double distanceKm, List<String> agreements, List<String> differences)
    {
        static SignalListingView of(SurveyReference.Comparison comparison)
        {
            if(comparison == null)
            {
                return null;
            }

            FrequencyCandidate candidate = comparison.candidate();

            if(candidate == null)
            {
                return new SignalListingView(comparison.status().name(), null, null, null, null, null, null, null,
                    List.of(), List.of());
            }

            return new SignalListingView(comparison.status().name(), candidate.title(), candidate.alphaTag(),
                candidate.mode(), candidate.tone(), candidate.use(), candidate.source(),
                Double.isNaN(comparison.distanceKilometers()) ? null : comparison.distanceKilometers(),
                comparison.agreements(), comparison.differences());
        }
    }

    public record SignalHourView(long start, long activeMs) {}

    /**
     * Channel for a user of a signal's frequency
     * @param filter that the channel has so that it only decodes this user, or null
     * @param config of the channel, which isn't in the playlist yet
     */
    public record SignalChannelView(String protocol, String code, String filter, PlaylistConfig.ChannelConfig config) {}

    public record SignalAnnotationRequest(String label, String notes, boolean ignored) {}

    /**
     * @param state OFF, WAITING or RUNNING
     */
    public record SignalLogStatusView(String state, String message, String tuner, long since,
                                      boolean referenceAvailable) {}

    public record SignalLogSettingsView(SignalLogConfiguration settings, List<String> tuners) {}
}
