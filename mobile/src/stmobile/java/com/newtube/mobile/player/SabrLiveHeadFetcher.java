package com.newtube.mobile.player;

import androidx.annotation.Nullable;

import com.liskovsoft.mediaserviceinterfaces.data.MediaItemFormatInfo;
import com.liskovsoft.sharedutils.mylogger.Log;
import com.liskovsoft.sharedutils.okhttp.OkHttpManager;
import com.liskovsoft.youtubeapi.videoinfo.SabrLiveHead;
import com.liskovsoft.youtubeapi.videoinfo.models.SabrLiveCapability;
import com.newtube.sabr.SabrLiveHeadProtocol;
import com.newtube.sabr.proto.videostreaming.StreamerContext;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * NEWTUBE(live-sabr-phase2): a live stream's head over SABR, for one whose formats have no URLs
 * (see SabrLiveHead, SabrLiveHeadProtocol): on the app's OkHttp client, the connection closed
 * once the live metadata is read. Ported from upstream's SabrLiveHeadFetcher; fork differences:
 * the user agent is this app's media UA (upstream's DefaultHeaders.APP_USER_AGENT doesn't exist
 * here), the "rn" query parameter is set with OkHttp's HttpUrl (no Utils.updateQuery here), the
 * protocol's fork-local values are converted at this boundary, and install() also enables
 * MediaServiceCore's SabrLiveCapability - upstream gates the same paths on a user preference
 * this fork doesn't have, so "a source is installed" is the gate.
 */
public final class SabrLiveHeadFetcher implements SabrLiveHead.Source {
    private static final String TAG = SabrLiveHeadFetcher.class.getSimpleName();
    private static final MediaType PROTOBUF = MediaType.parse("application/x-protobuf");
    private static final int MAX_REDIRECTS = 2;
    private static final long TIMEOUT_MS = 5_000;

    /** Idempotent: installs the head source and enables the capability that consults it. */
    public static void install() {
        SabrLiveHead.setSource(new SabrLiveHeadFetcher());
        SabrLiveCapability.setEnabled(true);
    }

    @Nullable
    @Override
    public SabrLiveHead fetch(String serverAbrStreamingUrl, String videoPlaybackUstreamerConfig, @Nullable String poToken,
                              MediaItemFormatInfo.ClientInfo clientInfo, SabrLiveHead.Format audio,
                              @Nullable SabrLiveHead.Format video) throws IOException {
        StreamerContext.ClientInfo protoClient = toProtoClientInfo(clientInfo);

        if (protoClient == null) {
            return null;
        }

        byte[] body = SabrLiveHeadProtocol.createRequestBody(videoPlaybackUstreamerConfig, poToken, protoClient,
                toProtocolFormat(audio), video != null ? toProtocolFormat(video) : null);
        OkHttpClient client = OkHttpManager.instance().getClient().newBuilder()
                .callTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .build();
        String url = serverAbrStreamingUrl;

        for (int i = 0; i <= MAX_REDIRECTS; i++) {
            HttpUrl parsed = HttpUrl.parse(url);

            if (parsed == null) {
                return null;
            }

            HttpUrl httpUrl = parsed.newBuilder().setQueryParameter("rn", "0").build();

            Request request = new Request.Builder()
                    .url(httpUrl)
                    .header("User-Agent", Media3SourceFactory.MEDIA_USER_AGENT)
                    .header("Accept", "application/vnd.yt-ump")
                    .post(RequestBody.create(PROTOBUF, body))
                    .build();

            try (Response response = client.newCall(request).execute()) {
                ResponseBody responseBody = response.body();

                if (!response.isSuccessful() || responseBody == null) {
                    Log.e(TAG, "Response %s", response.code());
                    return null;
                }

                SabrLiveHeadProtocol.Result result = SabrLiveHeadProtocol.readResponse(responseBody.byteStream());

                if (result.head != null || result.redirectUrl == null) {
                    return result.head != null ? new SabrLiveHead(result.head.headSequenceNumber,
                            result.head.headTimeMs, result.head.wallTimeMs) : null;
                }

                url = result.redirectUrl;
            }
        }

        return null;
    }

    private static SabrLiveHeadProtocol.Format toProtocolFormat(SabrLiveHead.Format format) {
        return new SabrLiveHeadProtocol.Format(format.itag, format.lastModified, format.xtags, format.bitrate);
    }

    /**
     * The protocol client info from the answer's, built exactly as SabrStreamInfo builds it
     * (client names are carried in the form the metadata layer uses, while the protocol enum
     * spells every constant upper case). Null when the name names no protocol client: then the
     * request cannot be built as the player's would be.
     */
    @Nullable
    private static StreamerContext.ClientInfo toProtoClientInfo(MediaItemFormatInfo.ClientInfo clientInfo) {
        if (clientInfo == null || clientInfo.getClientName() == null || clientInfo.getClientVersion() == null) {
            return null;
        }

        try {
            StreamerContext.ClientInfo.Builder builder = StreamerContext.ClientInfo.newBuilder()
                    .setClientName(StreamerContext.ClientName.valueOf(
                            clientInfo.getClientName().toUpperCase(Locale.ROOT)))
                    .setClientVersion(clientInfo.getClientVersion());
            if (clientInfo.getOsName() != null) builder.setOsName(clientInfo.getOsName());
            if (clientInfo.getOsVersion() != null) builder.setOsVersion(clientInfo.getOsVersion());
            return builder.build();
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
