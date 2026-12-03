package com.newtube.sabr;

import android.util.Base64;

import androidx.annotation.Nullable;

import com.google.protobuf.ByteString;
import com.newtube.sabr.proto.misc.FormatId;
import com.newtube.sabr.proto.videostreaming.ClientAbrState;
import com.newtube.sabr.proto.videostreaming.LiveMetadata;
import com.newtube.sabr.proto.videostreaming.SabrRedirect;
import com.newtube.sabr.proto.videostreaming.StreamerContext;
import com.newtube.sabr.proto.videostreaming.VideoPlaybackAbrRequest;
import com.newtube.sabr.ump.UMPDecoder;
import com.newtube.sabr.ump.UMPPart;
import com.newtube.sabr.ump.UMPPartId;

import java.io.IOException;
import java.io.InputStream;

/**
 * NEWTUBE(live-sabr-phase2): the SABR side of a live stream's head, ported from upstream's
 * SabrLiveHeadProtocol: the player's first request (audio only, both tracks' formats named) and
 * the live metadata its response starts with, before any media. The HTTP is the app's.
 *
 * <p>Fork adaptations: this module depends on neither MediaServiceCore nor the media service
 * interfaces, so the request takes the already-built protocol {@link StreamerContext.ClientInfo}
 * (the app builds it from the answer's client info exactly as {@link SabrStreamInfo} does) and
 * fork-local {@link Format}/{@link Head} values instead of upstream's MediaServiceCore types;
 * and the response is read with this module's bounded {@link UMPDecoder} instead of upstream's
 * own varint reader - a single part larger than the whole read budget is refused outright
 * (upstream skips it and then stops on the same budget), which ends at the same "no head".
 */
public final class SabrLiveHeadProtocol {
    /**
     * Of a response read for its live metadata, which comes before the media (seen in each
     * response, 2026-11-15)
     */
    private static final int MAX_READ_BYTES = 256 * 1024;
    /** Server-side track-type selector for audio alone; see {@link SabrProtocol}'s note. */
    private static final int TRACK_TYPES_AUDIO_ONLY = 1;

    /** Of a request (see FormatId): a format the head is asked with. */
    public static final class Format {
        public final int itag;
        public final long lastModified;
        @Nullable public final String xtags;
        public final int bitrate;

        public Format(int itag, long lastModified, @Nullable String xtags, int bitrate) {
            this.itag = itag;
            this.lastModified = lastModified;
            this.xtags = xtags;
            this.bitrate = bitrate;
        }
    }

    /** A live stream's head, as its SABR stream tells it (LiveMetadata). */
    public static final class Head {
        public final int headSequenceNumber;
        public final long headTimeMs;
        public final long wallTimeMs;

        public Head(int headSequenceNumber, long headTimeMs, long wallTimeMs) {
            this.headSequenceNumber = headSequenceNumber;
            this.headTimeMs = headTimeMs;
            this.wallTimeMs = wallTimeMs;
        }

        @Override
        public String toString() {
            return "head " + headSequenceNumber + " at " + headTimeMs + " ms";
        }
    }

    /**
     * What a response said: the head, or the URL the server sends the stream to, or neither
     * (an error, the media came first)
     */
    public static final class Result {
        @Nullable public final Head head;
        @Nullable public final String redirectUrl;

        private Result(@Nullable Head head, @Nullable String redirectUrl) {
            this.head = head;
            this.redirectUrl = redirectUrl;
        }
    }

    private SabrLiveHeadProtocol() {
    }

    /**
     * As the player's first request for its audio track: both tracks' formats named, audio
     * enabled. The PO token rides in the streamer context, as upstream's does (and as the VOD
     * requests now do - see {@link SabrProtocol}).
     */
    public static byte[] createRequestBody(String videoPlaybackUstreamerConfig, @Nullable String poToken,
                                           StreamerContext.ClientInfo clientInfo, Format audio,
                                           @Nullable Format video) {
        StreamerContext.Builder streamerContext = StreamerContext.newBuilder()
                .setClientInfo(clientInfo);

        if (poToken != null && !poToken.isEmpty()) {
            streamerContext.setPoToken(ByteString.copyFrom(Base64.decode(poToken, Base64.URL_SAFE)));
        }

        VideoPlaybackAbrRequest.Builder request = VideoPlaybackAbrRequest.newBuilder()
                .setClientAbrState(ClientAbrState.newBuilder()
                        .setSabrForceMaxNetworkInterruptionDurationMs(0)
                        .setPlaybackRate(1)
                        .setPlayerTimeMs(0)
                        .setClientViewportIsFlexible(false)
                        .setBandwidthEstimate(audio.bitrate)
                        .setDrcEnabled(false)
                        .setEnabledTrackTypesBitfield(TRACK_TYPES_AUDIO_ONLY)
                        .build())
                .addPreferredAudioFormatIds(toFormatId(audio))
                .setVideoPlaybackUstreamerConfig(ByteString.copyFrom(Base64.decode(videoPlaybackUstreamerConfig, Base64.URL_SAFE)))
                .setStreamerContext(streamerContext.build());

        if (video != null) {
            request.addPreferredVideoFormatIds(toFormatId(video));
        }

        return request.build().toByteArray();
    }

    private static FormatId toFormatId(Format format) {
        FormatId.Builder formatId = FormatId.newBuilder()
                .setItag(format.itag);

        // A live stream's formats have none: -1 named a format the server doesn't have, and it answered with a reload
        if (format.lastModified > 0) {
            formatId.setLastModified(format.lastModified);
        }

        if (format.xtags != null && !format.xtags.isEmpty()) {
            formatId.setXtags(format.xtags);
        }

        return formatId.build();
    }

    /**
     * Reads the response up to its live metadata (the rest is left unread, to be closed)
     */
    public static Result readResponse(InputStream stream) throws IOException {
        UMPDecoder decoder = new UMPDecoder(MAX_READ_BYTES);
        long read = 0;

        while (read < MAX_READ_BYTES) {
            UMPPart part = decoder.decode(stream);

            if (part == null) {
                return new Result(null, null); // the response ended
            }

            switch (part.partId) {
                case UMPPartId.LIVE_METADATA: {
                    LiveMetadata metadata = LiveMetadata.parseFrom(part.toStream());
                    return new Result(new Head(metadata.getHeadSequenceNumber(), metadata.getHeadSequenceTimeMs(),
                            metadata.getWallTimeMs()), null);
                }
                case UMPPartId.SABR_REDIRECT: {
                    SabrRedirect redirect = SabrRedirect.parseFrom(part.toStream());
                    return new Result(null, redirect.hasRedirectUrl() ? redirect.getRedirectUrl() : null);
                }
                case UMPPartId.SABR_ERROR:
                case UMPPartId.RELOAD_PLAYER_RESPONSE:
                case UMPPartId.MEDIA_HEADER:
                case UMPPartId.MEDIA:
                    return new Result(null, null);
                default:
                    part.skip();
            }

            read += part.size;
        }

        return new Result(null, null);
    }
}
