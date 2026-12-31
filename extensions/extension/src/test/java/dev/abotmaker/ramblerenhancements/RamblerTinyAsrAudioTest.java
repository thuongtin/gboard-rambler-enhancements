package dev.abotmaker.ramblerenhancements;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.media.MediaCodec;

import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class RamblerTinyAsrAudioTest {

    @After
    public void tearDown() {
        RamblerTinyAsrAudio.setDecoderFactoryForTesting(null);
    }

    static byte[] validOpusHead(int channels, int preSkip, int inputRate) {
        byte[] head = new byte[19];
        System.arraycopy("OpusHead".getBytes(StandardCharsets.US_ASCII), 0, head, 0, 8);
        head[8] = 1; // version
        head[9] = (byte) channels;
        head[10] = (byte) (preSkip & 0xFF);
        head[11] = (byte) ((preSkip >>> 8) & 0xFF);
        head[12] = (byte) (inputRate & 0xFF);
        head[13] = (byte) ((inputRate >>> 8) & 0xFF);
        head[14] = (byte) ((inputRate >>> 16) & 0xFF);
        head[15] = (byte) ((inputRate >>> 24) & 0xFF);
        return head;
    }

    static byte[] validOggHeaders(int channels, int preSkip) {
        return OggSamples.join(
                OggSamples.page(0, validOpusHead(channels, preSkip, 16_000)),
                OggSamples.page(0, "OpusTags\0\0\0\0".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    public void parsesValidAndRejectsInvalidOpusHead() {
        RamblerTinyAsrAudio.OpusHeader head =
                RamblerTinyAsrAudio.parseOpusHead(validOpusHead(1, 312, 16_000));
        assertNotNull(head);
        assertEquals(1, head.version);
        assertEquals(1, head.channels);
        assertEquals(312, head.preSkip);
        assertEquals(16_000, head.inputSampleRate);
        assertEquals(6_500_000L, head.preSkipNs());

        assertNull(RamblerTinyAsrAudio.parseOpusHead(new byte[10]));
        assertNull(RamblerTinyAsrAudio.parseOpusHead(validOpusHead(0, 0, 16_000)));
        assertNull(RamblerTinyAsrAudio.parseOpusHead("NotOpusHead123456789".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    public void incrementalDemuxerHandlesSplitChunksAndMultiSegmentPackets() {
        byte[] bigPacket = new byte[600]; // spans 3 Ogg segments (255 + 255 + 90)
        for (int i = 0; i < bigPacket.length; i++) {
            bigPacket[i] = (byte) (i & 0xFF);
        }
        byte[] secondPacket = new byte[]{1, 2, 3, 4, 5};
        byte[] full = OggSamples.join(
                validOggHeaders(1, 312),
                OggSamples.page(960, bigPacket),
                OggSamples.page(1920, secondPacket));

        RamblerTinyAsrAudio.IncrementalDemuxer demuxer = new RamblerTinyAsrAudio.IncrementalDemuxer();
        ByteArrayOutputStream collectedCount = new ByteArrayOutputStream();
        int packetCount = 0;
        byte[] firstRecovered = null;
        byte[] secondRecovered = null;

        // Feed in tiny 17-byte slices to verify buffering across partial Ogg headers/pages.
        for (int off = 0; off < full.length; off += 17) {
            int len = Math.min(17, full.length - off);
            byte[] slice = new byte[len];
            System.arraycopy(full, off, slice, 0, len);
            List<byte[]> out = demuxer.feed(slice);
            for (byte[] p : out) {
                if (packetCount == 0) {
                    firstRecovered = p;
                } else if (packetCount == 1) {
                    secondRecovered = p;
                }
                packetCount++;
                collectedCount.write(p.length);
            }
        }

        assertNotNull(demuxer.header());
        assertEquals(2, packetCount);
        assertEquals(600, firstRecovered.length);
        assertEquals((byte) 0, firstRecovered[0]);
        assertEquals((byte) (599 & 0xFF), firstRecovered[599]);
        assertEquals(5, secondRecovered.length);
        assertEquals(5, secondRecovered[4]);
    }

    @Test
    public void pcmConverterDownmixesPreSkipsAndDecimates48kTo16k() {
        // 48 kHz stereo with 3 frames pre-skip + 12 active frames of constant +0.5/-0.5 -> average 0.25
        RamblerTinyAsrAudio.Pcm16To16kMono conv =
                new RamblerTinyAsrAudio.Pcm16To16kMono(48_000, 2, 3);
        short[] pcm = new short[15 * 2];
        // First 3 stereo frames are garbage that must be pre-skipped.
        for (int f = 0; f < 3; f++) {
            pcm[f * 2] = 30_000;
            pcm[f * 2 + 1] = 30_000;
        }
        // Next 12 stereo frames have L = 16384 (+0.5), R = 0 -> mono = +0.25
        for (int f = 3; f < 15; f++) {
            pcm[f * 2] = 16_384;
            pcm[f * 2 + 1] = 0;
        }
        float[] out = conv.processSamples(pcm, 0, pcm.length);
        assertTrue("Expected ~4 decimated samples, got " + out.length, out.length >= 3 && out.length <= 4);
        for (float v : out) {
            assertEquals(0.25f, v, 0.01f);
        }
    }

    @Test
    public void pcmConverterPassesThrough16kMonoExact() {
        RamblerTinyAsrAudio.Pcm16To16kMono conv =
                new RamblerTinyAsrAudio.Pcm16To16kMono(16_000, 1, 0);
        short[] pcm = new short[]{0, 16_384, -16_384, Short.MAX_VALUE, Short.MIN_VALUE};
        float[] out = conv.processSamples(pcm, 0, pcm.length);
        assertEquals(5, out.length);
        assertEquals(0.0f, out[0], 1e-5f);
        assertEquals(0.5f, out[1], 1e-5f);
        assertEquals(-0.5f, out[2], 1e-5f);
        assertTrue(out[3] > 0.99f && out[3] <= 1.0f);
        assertEquals(-1.0f, out[4], 1e-5f);
    }

    @Test
    public void decodeOggTo16kFloatUsesInjectedDecoderAndFlushes() throws Exception {
        RamblerTinyAsrAudio.setDecoderFactoryForTesting(header -> new RamblerTinyAsrAudio.StreamingDecoder() {
            @Override
            public float[] decodePacket(byte[] opusPacket) {
                return new float[]{0.1f, 0.2f};
            }

            @Override
            public float[] flush() {
                return new float[]{0.3f};
            }

            @Override
            public void close() {
            }
        });
        byte[] stream = OggSamples.join(
                validOggHeaders(1, 0),
                OggSamples.page(960, new byte[]{1, 2, 3}),
                OggSamples.page(1920, new byte[]{4, 5, 6}));
        float[] pcm = RamblerTinyAsrAudio.decodeOggTo16kFloat(stream);
        assertEquals(5, pcm.length);
        assertEquals(0.1f, pcm[0], 1e-6f);
        assertEquals(0.3f, pcm[4], 1e-6f);
    }

    private static final class BackpressuredCodec implements RamblerTinyAsrAudio.CodecSurface {
        final int rejectInputCalls;
        int inputDequeueCalls;
        final List<byte[]> queuedPackets = new ArrayList<>();
        boolean eosQueued;
        private final ByteBuffer inputBuffer = ByteBuffer.allocate(256);
        private int pendingOutputs;

        BackpressuredCodec(int rejectInputCalls, int pendingOutputs) {
            this.rejectInputCalls = rejectInputCalls;
            this.pendingOutputs = pendingOutputs;
        }

        @Override
        public int dequeueInputBuffer(long timeoutUs) {
            inputDequeueCalls++;
            return inputDequeueCalls <= rejectInputCalls ? -1 : 0;
        }

        @Override
        public ByteBuffer getInputBuffer(int index) {
            return inputBuffer;
        }

        @Override
        public void queueInputBuffer(int index, int offset, int size, long ptsUs, int flags) {
            if ((flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                eosQueued = true;
                return;
            }
            byte[] copy = new byte[size];
            inputBuffer.position(offset);
            inputBuffer.get(copy, 0, size);
            queuedPackets.add(copy);
            pendingOutputs++;
        }

        @Override
        public int dequeueOutputBuffer(MediaCodec.BufferInfo info, long timeoutUs) {
            if (pendingOutputs > 0) {
                pendingOutputs--;
                info.offset = 0;
                info.size = 18; // 9 PCM16 samples at 48 kHz -> ~3 samples at 16 kHz
                info.flags = eosQueued && pendingOutputs == 0
                        ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0;
                return 0;
            }
            if (eosQueued) {
                info.offset = 0;
                info.size = 0;
                info.flags = MediaCodec.BUFFER_FLAG_END_OF_STREAM;
                return 0;
            }
            return -1;
        }

        @Override
        public ByteBuffer getOutputBuffer(int index) {
            ByteBuffer buf = ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < 9; i++) {
                buf.putShort((short) 8_192);
            }
            buf.flip();
            return buf;
        }

        @Override public void releaseOutputBuffer(int index, boolean render) { }
        @Override public int outputSampleRate(int fallback) { return fallback; }
        @Override public int outputChannelCount(int fallback) { return fallback; }
        @Override public void stop() { }
        @Override public void release() { }
    }

    @Test
    public void backpressuredDecoderRetriesAfterDrainingAndSubmitsPacket() throws Exception {
        // Codec rejects the first 3 input dequeues while output drains, then frees slot on attempt 4.
        RamblerTinyAsrAudio.OpusHeader header =
                RamblerTinyAsrAudio.parseOpusHead(validOpusHead(1, 0, 16_000));
        BackpressuredCodec fakeCodec = new BackpressuredCodec(3, 2);
        byte[] opusPacket = new byte[]{0x11, 0x22, 0x33, 0x44};

        try (RamblerTinyAsrAudio.MediaCodecOpusDecoder decoder =
                new RamblerTinyAsrAudio.MediaCodecOpusDecoder(header, fakeCodec)) {
            float[] out = decoder.decodePacket(opusPacket);
            assertEquals("Packet must be queued once backpressure clears", 1, fakeCodec.queuedPackets.size());
            assertArrayEquals(opusPacket, fakeCodec.queuedPackets.get(0));
            assertTrue("Drained PCM samples should be returned", out.length > 0);
        }
    }

    @Test
    public void persistentlyBackpressuredDecoderThrowsIoExceptionInsteadOfDroppingPacket() {
        RamblerTinyAsrAudio.OpusHeader header =
                RamblerTinyAsrAudio.parseOpusHead(validOpusHead(1, 0, 16_000));
        BackpressuredCodec stuckCodec = new BackpressuredCodec(Integer.MAX_VALUE, 0);

        try (RamblerTinyAsrAudio.MediaCodecOpusDecoder decoder =
                new RamblerTinyAsrAudio.MediaCodecOpusDecoder(header, stuckCodec)) {
            decoder.decodePacket(new byte[]{1, 2, 3, 4});
            fail("Expected IOException when decoder remains persistently backpressured");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().toLowerCase().contains("backpressured"));
            assertEquals(0, stuckCodec.queuedPackets.size());
        }
    }

    @Test
    public void persistentlyBackpressuredFlushThrowsIoExceptionInsteadOfSkippingEos() {
        RamblerTinyAsrAudio.OpusHeader header =
                RamblerTinyAsrAudio.parseOpusHead(validOpusHead(1, 0, 16_000));
        BackpressuredCodec stuckCodec = new BackpressuredCodec(Integer.MAX_VALUE, 0);

        try (RamblerTinyAsrAudio.MediaCodecOpusDecoder decoder =
                new RamblerTinyAsrAudio.MediaCodecOpusDecoder(header, stuckCodec)) {
            decoder.flush();
            fail("Expected IOException when EOS cannot be queued during flush");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().toLowerCase().contains("backpressured"));
        }
    }
}
