package dev.abotmaker.ramblerenhancements;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Random;

public class RamblerOggAudioTest {
    @Test
    public void copiesTheSoundWhereverTheMessageHoldsIt() {
        for (int seed = 0; seed < 300; seed++) {
            Random random = new Random(seed);
            int depth = 1 + random.nextInt(4);
            int[] numbers = random.ints(depth, 1, 3000).toArray();
            RamblerOggAudio.PacketReader reader = new RamblerOggAudio.PacketReader();
            byte[] expected = new byte[0];
            byte[] copied = new byte[0];

            for (int i = random.nextInt(4); i > 0; i--) {
                byte[] settings = OggSamples.numberField(1, random.nextLong());
                assertEquals(0, reader.read(new OggSamples.Packet(settings)).length);
            }
            byte[] recording = OggSamples.join(OggSamples.headers(),
                    OggSamples.sound(random, 960), OggSamples.sound(random, 1920));
            // Packets are cut anywhere, not at the start of a page.
            for (int at = 0; at < recording.length; ) {
                int size = Math.min(recording.length - at, 4 + random.nextInt(400));
                byte[] piece = Arrays.copyOfRange(recording, at, at + size);
                at += size;
                byte[] message = piece;
                for (int level = depth - 1; level >= 0; level--) {
                    message = OggSamples.join(
                            OggSamples.numberField(numbers[level] + 1, random.nextInt()),
                            OggSamples.bytesField(numbers[level], message));
                }
                expected = OggSamples.join(expected, piece);
                copied = OggSamples.join(copied, reader.read(new OggSamples.Packet(message)));
            }
            assertArrayEquals("seed " + seed, expected, copied);
        }
    }

    @Test
    public void damagedMessagesNeverBreakTheRecording() {
        for (int seed = 0; seed < 3_000; seed++) {
            Random random = new Random(seed);
            byte[] message = OggSamples.bytesField(3, OggSamples.bytesField(
                    1, OggSamples.sound(random, 960)));
            for (int i = random.nextInt(6); i >= 0; i--) {
                message[random.nextInt(Math.min(40, message.length))] = (byte) random.nextInt();
            }
            message = Arrays.copyOf(message, random.nextInt(message.length + 1));
            int[] path = RamblerOggAudio.pathToOgg(message);
            if (path != null) {
                assertTrue(RamblerOggAudio.isOgg(RamblerOggAudio.fieldAt(message, path)));
            }
            RamblerOggAudio.headerEnd(message);
            RamblerOggAudio.wholePagesEnd(message);
        }
    }

    @Test
    public void givesUpOnPacketsItCannotRead() {
        RamblerOggAudio.PacketReader reader = new RamblerOggAudio.PacketReader();
        for (int i = 0; i < 8; i++) {
            assertFalse(reader.failed());
            assertEquals(0, reader.read(new Object()).length);
        }
        assertTrue(reader.failed());
        assertEquals(0, reader.read(OggSamples.audioPacket(OggSamples.headers())).length);
        assertNull(RamblerOggAudio.pathToOgg(new byte[0]));
    }

    @Test
    public void cutsExcerptsAtWholePages() {
        Random random = new Random(5);
        byte[] headers = OggSamples.headers();
        byte[] first = OggSamples.sound(random, 48_000);
        byte[] second = OggSamples.sound(random, 144_000);
        byte[] third = OggSamples.sound(random, 192_000);
        byte[] whole = OggSamples.join(headers, first, second);
        byte[] cut = OggSamples.join(whole, Arrays.copyOf(third, third.length - 1));

        assertEquals(headers.length, RamblerOggAudio.headerEnd(cut));
        assertEquals(whole.length, RamblerOggAudio.wholePagesEnd(cut));
        assertEquals(3_000, RamblerOggAudio.durationMs(cut, 0, whole.length));
        int from = headers.length + first.length;
        assertEquals(2_000, RamblerOggAudio.durationMs(cut, from, whole.length));
        assertArrayEquals(OggSamples.join(headers, second),
                RamblerOggAudio.excerpt(cut, headers.length, from, whole.length));
        assertArrayEquals(whole,
                RamblerOggAudio.excerpt(cut, headers.length, 0, whole.length));
        assertEquals(-1, RamblerOggAudio.headerEnd(first));
    }

    private static byte[] packet(int... bytes) {
        byte[] result = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) {
            result[i] = (byte) bytes[i];
        }
        return result;
    }

    @Test
    public void readsWhetherAnyoneSpokeInAPacket() {
        int wide20 = 9 << 3;
        int wide60 = 11 << 3;
        byte[][] silent = {
                packet(wide20),
                packet(wide20, 0x3F, 1),
                packet(wide20 | 4, 0x0F, 1),
                packet(wide60, 0x0F, 1),
                packet(13 << 3, 0x3F, 1),
                packet(20 << 3, 0xFF),
                packet(wide20 | 1, 0x3F, 1, 0x3F, 1),
                packet(wide20 | 2, 2, 0x3F, 1, 0x3F, 1, 1),
                packet(wide20 | 3, 2, 0x3F, 1, 0x3F, 1),
                packet(wide20 | 3, 0x80 | 0x40 | 2, 1, 3, 0x3F, 1, 1, 0x3F, 1, 0)};
        byte[][] notSilent = {
                packet(),
                packet(wide20, 0x80, 1),
                packet(wide20, 0x40, 1),
                packet(wide20 | 4, 0x20, 1),
                packet(wide60, 0x20, 1),
                packet(20 << 3, 0, 0),
                packet(wide20 | 1, 0x3F, 1, 0x80, 1),
                packet(wide20 | 1, 0x3F, 1, 1),
                packet(wide20 | 2, 9, 0x3F, 1),
                packet(wide20 | 2, 2, 0x3F, 1, 0x80, 1),
                packet(wide20 | 3),
                packet(wide20 | 3, 0),
                packet(wide20 | 3, 0x40 | 1, 9, 0x3F),
                packet(wide20 | 3, 2, 0x3F, 1, 0x80, 1)};
        for (int i = 0; i < silent.length; i++) {
            assertTrue("silent " + i, RamblerOpusPacket.hasNoSpeech(silent[i]));
        }
        for (int i = 0; i < notSilent.length; i++) {
            assertFalse("not silent " + i, RamblerOpusPacket.hasNoSpeech(notSilent[i]));
        }
        for (int seed = 0; seed < 5_000; seed++) {
            Random random = new Random(seed);
            byte[] damaged = new byte[random.nextInt(12)];
            random.nextBytes(damaged);
            RamblerOpusPacket.hasNoSpeech(damaged);
        }
    }

    @Test
    public void onlyACompleteRecordingWithoutSpeechIsSilent() {
        byte[] quiet = OggSamples.join(
                OggSamples.headers(), OggSamples.silence(48_000), OggSamples.silence(96_000));
        assertTrue(RamblerOggAudio.hasNoSpeech(quiet));
        assertFalse("no sound at all", RamblerOggAudio.hasNoSpeech(OggSamples.headers()));
        assertFalse(RamblerOggAudio.hasNoSpeech(new byte[0]));
        assertFalse("cut off",
                RamblerOggAudio.hasNoSpeech(Arrays.copyOf(quiet, quiet.length - 1)));
        assertFalse("one word at the end", RamblerOggAudio.hasNoSpeech(OggSamples.join(
                quiet, OggSamples.page(96_960, packet(9 << 3, 0x80, 1)))));
    }
}
