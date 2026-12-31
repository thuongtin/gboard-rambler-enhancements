package dev.abotmaker.ramblerenhancements;

import android.media.MediaCodec;
import android.media.MediaFormat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Demuxes Gboard's tapped OggOpus byte stream into Opus packets and decodes them into 16 kHz mono
 * float32 PCM samples in {@code [-1.0, 1.0]} for Telegram TinyASR.
 */
final class RamblerTinyAsrAudio {
    static final int TARGET_SAMPLE_RATE = 16_000;
    static final int OPUS_SAMPLE_RATE = 48_000;
    private static final int OGG_PAGE_HEADER = 27;
    private static final long OPUS_SEEK_PREROLL_NS = 80_000_000L;
    private static final long CODEC_DEQUEUE_US = 10_000L;
    private static final int MAX_INPUT_RETRY_ATTEMPTS = 16;
    private static final int MAX_DRAIN_LOOPS = 64;

    private static final byte[] OPUS_HEAD_MAGIC = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd'};
    private static final byte[] OPUS_TAGS_MAGIC = {'O', 'p', 'u', 's', 'T', 'a', 'g', 's'};

    /** Parsed RFC 7845 OpusHead identification header. */
    static final class OpusHeader {
        final byte[] raw;
        final int version;
        final int channels;
        final int preSkip;
        final int inputSampleRate;

        OpusHeader(byte[] raw, int version, int channels, int preSkip, int inputSampleRate) {
            this.raw = raw;
            this.version = version;
            this.channels = channels;
            this.preSkip = preSkip;
            this.inputSampleRate = inputSampleRate;
        }

        long preSkipNs() {
            return (preSkip * 1_000_000_000L) / OPUS_SAMPLE_RATE;
        }
    }

    /** Complete demuxed OggOpus stream. */
    static final class OpusStream {
        final OpusHeader header;
        final List<byte[]> packets;

        OpusStream(OpusHeader header, List<byte[]> packets) {
            this.header = header;
            this.packets = packets;
        }
    }

    /** Streaming Opus packet decoder returning 16 kHz mono float32 PCM samples. */
    interface StreamingDecoder extends AutoCloseable {
        float[] decodePacket(byte[] opusPacket) throws IOException;

        float[] flush() throws IOException;

        @Override
        void close();
    }

    interface DecoderFactory {
        StreamingDecoder create(OpusHeader header) throws IOException;
    }

    private static final DecoderFactory DEFAULT_FACTORY = MediaCodecOpusDecoder::new;
    private static volatile DecoderFactory decoderFactory = DEFAULT_FACTORY;

    private RamblerTinyAsrAudio() {
    }

    static void setDecoderFactoryForTesting(DecoderFactory factory) {
        decoderFactory = factory == null ? DEFAULT_FACTORY : factory;
    }

    static StreamingDecoder openDecoder(OpusHeader header) throws IOException {
        return decoderFactory.create(header);
    }

    /** Parses an RFC 7845 OpusHead packet, or returns null when invalid. */
    static OpusHeader parseOpusHead(byte[] packet) {
        if (packet == null || packet.length < 19 || !startsWith(packet, OPUS_HEAD_MAGIC)) {
            return null;
        }
        int version = packet[8] & 0xFF;
        int channels = packet[9] & 0xFF;
        if (channels < 1 || channels > 8) {
            return null;
        }
        int preSkip = (packet[10] & 0xFF) | ((packet[11] & 0xFF) << 8);
        int inputSampleRate = (packet[12] & 0xFF)
                | ((packet[13] & 0xFF) << 8)
                | ((packet[14] & 0xFF) << 16)
                | ((packet[15] & 0xFF) << 24);
        byte[] copy = new byte[packet.length];
        System.arraycopy(packet, 0, copy, 0, packet.length);
        return new OpusHeader(copy, version, channels, preSkip, inputSampleRate);
    }

    /**
     * Incremental OggOpus page demuxer. Feed incoming Ogg bytes as they arrive from Gboard;
     * complete Opus packets are emitted in order as soon as their pages finish.
     */
    static final class IncrementalDemuxer {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final ByteArrayOutputStream openPacket = new ByteArrayOutputStream();
        private OpusHeader header;
        private boolean sawTags;

        OpusHeader header() {
            return header;
        }

        List<byte[]> feed(byte[] oggChunk) {
            List<byte[]> packets = new ArrayList<>();
            if (oggChunk == null || oggChunk.length == 0) {
                return packets;
            }
            buffer.write(oggChunk, 0, oggChunk.length);
            byte[] data = buffer.toByteArray();
            int consumed = 0;

            while (consumed < data.length) {
                if (!isOggMagic(data, consumed)) {
                    int next = findOggMagic(data, consumed + 1);
                    if (next < 0) {
                        consumed = Math.max(consumed, data.length - 3);
                        break;
                    }
                    consumed = next;
                }
                int pageEnd = completePageEnd(data, consumed);
                if (pageEnd < 0) {
                    break;
                }
                int segments = data[consumed + 26] & 0xFF;
                int bodyPos = consumed + OGG_PAGE_HEADER + segments;
                for (int i = 0; i < segments; i++) {
                    int segLen = data[consumed + OGG_PAGE_HEADER + i] & 0xFF;
                    if (segLen > 0) {
                        openPacket.write(data, bodyPos, segLen);
                        bodyPos += segLen;
                    }
                    if (segLen < 255) {
                        byte[] pkt = openPacket.toByteArray();
                        openPacket.reset();
                        onCompletePacket(pkt, packets);
                    }
                }
                consumed = pageEnd;
            }

            if (consumed > 0) {
                buffer.reset();
                if (consumed < data.length) {
                    buffer.write(data, consumed, data.length - consumed);
                }
            }
            return packets;
        }

        private void onCompletePacket(byte[] pkt, List<byte[]> out) {
            if (pkt.length == 0) {
                return;
            }
            if (header == null) {
                OpusHeader parsed = parseOpusHead(pkt);
                if (parsed != null) {
                    header = parsed;
                    return;
                }
            }
            if (!sawTags && startsWith(pkt, OPUS_TAGS_MAGIC)) {
                sawTags = true;
                return;
            }
            if (header != null) {
                out.add(pkt);
            }
        }
    }

    /** Demuxes a complete OggOpus recording, or returns null when it has no valid OpusHead. */
    static OpusStream demux(byte[] oggAudio) {
        if (oggAudio == null || oggAudio.length < OGG_PAGE_HEADER) {
            return null;
        }
        IncrementalDemuxer demuxer = new IncrementalDemuxer();
        List<byte[]> packets = demuxer.feed(oggAudio);
        OpusHeader header = demuxer.header();
        if (header == null) {
            return null;
        }
        return new OpusStream(header, packets);
    }

    /** Decodes a complete OggOpus recording into 16 kHz mono float32 PCM samples. */
    static float[] decodeOggTo16kFloat(byte[] oggAudio) throws IOException {
        OpusStream stream = demux(oggAudio);
        if (stream == null || stream.packets.isEmpty()) {
            return new float[0];
        }
        FloatBufferBuilder out = new FloatBufferBuilder(stream.packets.size() * 320);
        try (StreamingDecoder decoder = openDecoder(stream.header)) {
            for (byte[] packet : stream.packets) {
                out.append(decoder.decodePacket(packet));
            }
            out.append(decoder.flush());
        }
        return out.toArray();
    }

    /**
     * Stateful PCM16 -> 16 kHz mono float32 converter supporting multi-channel downmix, RFC 7845
     * pre-skip trimming, and clean 48 kHz -> 16 kHz 5-tap FIR anti-aliasing decimation.
     */
    static final class Pcm16To16kMono {
        private final int inputSampleRate;
        private final int channels;
        private int remainingSkipFrames;
        // 48k -> 16k decimation ring of the last 4 mono samples for seamless chunk boundaries.
        private final float[] history = new float[4];
        private int historyFill;
        private int phase;

        Pcm16To16kMono(int inputSampleRate, int channels, int preSkipFrames) {
            this.inputSampleRate = inputSampleRate > 0 ? inputSampleRate : OPUS_SAMPLE_RATE;
            this.channels = Math.max(1, channels);
            this.remainingSkipFrames = Math.max(0, preSkipFrames);
        }

        float[] processLittleEndianBytes(byte[] pcmBytes, int offset, int length) {
            int sampleCount = Math.max(0, length) / 2;
            short[] shorts = new short[sampleCount];
            for (int i = 0; i < sampleCount; i++) {
                int lo = pcmBytes[offset + i * 2] & 0xFF;
                int hi = pcmBytes[offset + i * 2 + 1];
                shorts[i] = (short) ((hi << 8) | lo);
            }
            return processSamples(shorts, 0, sampleCount);
        }

        float[] processSamples(short[] interleaved, int offset, int length) {
            int totalFrames = Math.max(0, length) / channels;
            if (totalFrames == 0) {
                return new float[0];
            }
            int skip = Math.min(remainingSkipFrames, totalFrames);
            remainingSkipFrames -= skip;
            int activeFrames = totalFrames - skip;
            if (activeFrames <= 0) {
                return new float[0];
            }

            float[] mono = new float[activeFrames];
            for (int f = 0; f < activeFrames; f++) {
                int base = offset + (skip + f) * channels;
                float sum = 0f;
                for (int c = 0; c < channels; c++) {
                    sum += interleaved[base + c] / 32768.0f;
                }
                mono[f] = clamp(sum / channels);
            }

            if (inputSampleRate == TARGET_SAMPLE_RATE) {
                return mono;
            }
            if (inputSampleRate == OPUS_SAMPLE_RATE) {
                return decimate3to1(mono);
            }
            return resampleLinear(mono, inputSampleRate, TARGET_SAMPLE_RATE);
        }

        private float[] decimate3to1(float[] mono) {
            int total = historyFill + mono.length;
            float[] combined = new float[total];
            System.arraycopy(history, 0, combined, 0, historyFill);
            System.arraycopy(mono, 0, combined, historyFill, mono.length);

            FloatBufferBuilder out = new FloatBufferBuilder(mono.length / 3 + 2);
            // 5-tap symmetric low-pass kernel [0.125, 0.25, 0.25, 0.25, 0.125] centered at index i.
            int i = phase;
            while (i + 2 < total) {
                float s0 = i >= 2 ? combined[i - 2] : combined[0];
                float s1 = i >= 1 ? combined[i - 1] : combined[0];
                float s2 = combined[i];
                float s3 = combined[i + 1];
                float s4 = combined[i + 2];
                out.append(clamp(0.125f * s0 + 0.25f * s1 + 0.25f * s2 + 0.25f * s3 + 0.125f * s4));
                i += 3;
            }
            int keep = Math.min(4, total);
            int start = total - keep;
            System.arraycopy(combined, start, history, 0, keep);
            historyFill = keep;
            phase = Math.max(0, i - start);
            return out.toArray();
        }

        static float[] resampleLinear(float[] input, int srcRate, int dstRate) {
            if (input.length == 0 || srcRate <= 0 || dstRate <= 0) {
                return new float[0];
            }
            if (srcRate == dstRate) {
                return input;
            }
            int outLen = (int) Math.max(1L, ((long) input.length * dstRate) / srcRate);
            float[] out = new float[outLen];
            double ratio = (double) srcRate / (double) dstRate;
            for (int i = 0; i < outLen; i++) {
                double pos = i * ratio;
                int idx = (int) pos;
                double frac = pos - idx;
                float a = input[Math.min(idx, input.length - 1)];
                float b = input[Math.min(idx + 1, input.length - 1)];
                out[i] = clamp((float) (a + (b - a) * frac));
            }
            return out;
        }
    }

    /** Minimal testable surface over Android {@link MediaCodec}. */
    interface CodecSurface {
        int dequeueInputBuffer(long timeoutUs);

        ByteBuffer getInputBuffer(int index);

        void queueInputBuffer(int index, int offset, int size, long ptsUs, int flags);

        int dequeueOutputBuffer(MediaCodec.BufferInfo info, long timeoutUs);

        ByteBuffer getOutputBuffer(int index);

        void releaseOutputBuffer(int index, boolean render);

        int outputSampleRate(int fallback);

        int outputChannelCount(int fallback);

        void stop();

        void release();
    }

    private static final class PlatformMediaCodec implements CodecSurface {
        private final MediaCodec codec;

        PlatformMediaCodec(MediaCodec codec) {
            this.codec = codec;
        }

        @Override
        public int dequeueInputBuffer(long timeoutUs) {
            return codec.dequeueInputBuffer(timeoutUs);
        }

        @Override
        public ByteBuffer getInputBuffer(int index) {
            return codec.getInputBuffer(index);
        }

        @Override
        public void queueInputBuffer(int index, int offset, int size, long ptsUs, int flags) {
            codec.queueInputBuffer(index, offset, size, ptsUs, flags);
        }

        @Override
        public int dequeueOutputBuffer(MediaCodec.BufferInfo info, long timeoutUs) {
            return codec.dequeueOutputBuffer(info, timeoutUs);
        }

        @Override
        public ByteBuffer getOutputBuffer(int index) {
            return codec.getOutputBuffer(index);
        }

        @Override
        public void releaseOutputBuffer(int index, boolean render) {
            codec.releaseOutputBuffer(index, render);
        }

        @Override
        public int outputSampleRate(int fallback) {
            MediaFormat outFormat = codec.getOutputFormat();
            return outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : fallback;
        }

        @Override
        public int outputChannelCount(int fallback) {
            MediaFormat outFormat = codec.getOutputFormat();
            return outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : fallback;
        }

        @Override
        public void stop() {
            codec.stop();
        }

        @Override
        public void release() {
            codec.release();
        }
    }

    /** Android platform Opus decoder backed by {@code MediaCodec} ({@code audio/opus}). */
    static final class MediaCodecOpusDecoder implements StreamingDecoder {
        private final CodecSurface codec;
        private Pcm16To16kMono resampler;
        private int channels;
        private final int preSkip;
        private long ptsUs;
        private boolean eosQueued;
        private boolean closed;

        MediaCodecOpusDecoder(OpusHeader header) throws IOException {
            this(header, createPlatformCodec(header));
        }

        MediaCodecOpusDecoder(OpusHeader header, CodecSurface codec) {
            this.channels = header.channels;
            this.preSkip = header.preSkip;
            this.resampler = new Pcm16To16kMono(OPUS_SAMPLE_RATE, header.channels, header.preSkip);
            this.codec = codec;
        }

        private static CodecSurface createPlatformCodec(OpusHeader header) throws IOException {
            MediaCodec created = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
            try {
                MediaFormat format = MediaFormat.createAudioFormat(
                        MediaFormat.MIMETYPE_AUDIO_OPUS, OPUS_SAMPLE_RATE, header.channels);
                format.setByteBuffer("csd-0", ByteBuffer.wrap(header.raw));
                format.setByteBuffer("csd-1", nativeLongBuffer(header.preSkipNs()));
                format.setByteBuffer("csd-2", nativeLongBuffer(OPUS_SEEK_PREROLL_NS));
                created.configure(format, null, null, 0);
                created.start();
                return new PlatformMediaCodec(created);
            } catch (Throwable err) {
                try {
                    created.release();
                } catch (Throwable ignored) {
                }
                throw new IOException("Failed to start MediaCodec Opus decoder", err);
            }
        }

        @Override
        public float[] decodePacket(byte[] opusPacket) throws IOException {
            if (closed || opusPacket == null || opusPacket.length == 0) {
                return new float[0];
            }
            FloatBufferBuilder out = new FloatBufferBuilder(320);
            int inputIdx = dequeueInputWithDrain(out, "decode");
            ByteBuffer inBuf = codec.getInputBuffer(inputIdx);
            if (inBuf == null) {
                throw new IOException("Opus decoder returned null input buffer");
            }
            inBuf.clear();
            if (opusPacket.length > inBuf.remaining()) {
                throw new IOException(
                        "Opus packet (" + opusPacket.length + " B) exceeds codec buffer ("
                                + inBuf.remaining() + " B)");
            }
            inBuf.put(opusPacket, 0, opusPacket.length);
            codec.queueInputBuffer(inputIdx, 0, opusPacket.length, ptsUs, 0);
            ptsUs += 20_000L;
            drain(out, false);
            return out.toArray();
        }

        @Override
        public float[] flush() throws IOException {
            if (closed) {
                return new float[0];
            }
            FloatBufferBuilder out = new FloatBufferBuilder(640);
            if (!eosQueued) {
                int inputIdx = dequeueInputWithDrain(out, "flush");
                codec.queueInputBuffer(inputIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                eosQueued = true;
            }
            drain(out, eosQueued);
            return out.toArray();
        }

        private int dequeueInputWithDrain(FloatBufferBuilder out, String phase) throws IOException {
            for (int attempt = 0; attempt < MAX_INPUT_RETRY_ATTEMPTS; attempt++) {
                int inputIdx = codec.dequeueInputBuffer(CODEC_DEQUEUE_US);
                if (inputIdx >= 0) {
                    return inputIdx;
                }
                drain(out, false);
            }
            throw new IOException(
                    "Opus decoder input backpressured during " + phase
                            + " after " + MAX_INPUT_RETRY_ATTEMPTS + " attempts");
        }

        private void drain(FloatBufferBuilder out, boolean untilEos) {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            for (int loop = 0; loop < MAX_DRAIN_LOOPS; loop++) {
                int outIdx = codec.dequeueOutputBuffer(info, untilEos ? CODEC_DEQUEUE_US : 0L);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    int sr = codec.outputSampleRate(OPUS_SAMPLE_RATE);
                    int ch = codec.outputChannelCount(channels);
                    if (sr != OPUS_SAMPLE_RATE || ch != channels) {
                        channels = ch;
                        resampler = new Pcm16To16kMono(sr, ch, preSkip);
                    }
                    continue;
                }
                if (outIdx < 0) {
                    if (!untilEos) {
                        break;
                    }
                    continue;
                }
                try {
                    ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        byte[] pcm = new byte[info.size];
                        outBuf.get(pcm);
                        out.append(resampler.processLittleEndianBytes(pcm, 0, pcm.length));
                    }
                } finally {
                    codec.releaseOutputBuffer(outIdx, false);
                }
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break;
                }
            }
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                codec.stop();
            } catch (Throwable ignored) {
            }
            try {
                codec.release();
            } catch (Throwable ignored) {
            }
        }

        private static ByteBuffer nativeLongBuffer(long value) {
            ByteBuffer buf = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder());
            buf.putLong(value);
            buf.flip();
            return buf;
        }
    }

    static final class FloatBufferBuilder {
        private float[] data;
        private int size;

        FloatBufferBuilder(int initialCapacity) {
            this.data = new float[Math.max(16, initialCapacity)];
        }

        void append(float sample) {
            ensure(size + 1);
            data[size++] = sample;
        }

        void append(float[] samples) {
            if (samples == null || samples.length == 0) {
                return;
            }
            ensure(size + samples.length);
            System.arraycopy(samples, 0, data, size, samples.length);
            size += samples.length;
        }

        int size() {
            return size;
        }

        float[] toArray() {
            float[] out = new float[size];
            System.arraycopy(data, 0, out, 0, size);
            return out;
        }

        private void ensure(int needed) {
            if (needed <= data.length) {
                return;
            }
            int next = Math.max(needed, data.length * 2);
            float[] grown = new float[next];
            System.arraycopy(data, 0, grown, 0, size);
            data = grown;
        }
    }

    private static boolean isOggMagic(byte[] data, int at) {
        return at + 4 <= data.length
                && data[at] == 'O' && data[at + 1] == 'g'
                && data[at + 2] == 'g' && data[at + 3] == 'S';
    }

    private static int findOggMagic(byte[] data, int from) {
        for (int i = from; i + 4 <= data.length; i++) {
            if (isOggMagic(data, i)) {
                return i;
            }
        }
        return -1;
    }

    private static int completePageEnd(byte[] data, int start) {
        if (!isOggMagic(data, start) || data.length - start < OGG_PAGE_HEADER) {
            return -1;
        }
        int segments = data[start + 26] & 0xFF;
        int end = start + OGG_PAGE_HEADER + segments;
        if (end > data.length) {
            return -1;
        }
        for (int i = 0; i < segments; i++) {
            end += data[start + OGG_PAGE_HEADER + i] & 0xFF;
        }
        return end > data.length ? -1 : end;
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        if (data == null || data.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static float clamp(float v) {
        if (v > 1.0f) {
            return 1.0f;
        }
        if (v < -1.0f) {
            return -1.0f;
        }
        return v;
    }
}
