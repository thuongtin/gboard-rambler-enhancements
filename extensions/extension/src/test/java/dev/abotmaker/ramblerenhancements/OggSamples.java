package dev.abotmaker.ramblerenhancements;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Random;

/** Recordings and packets shaped like the ones Gboard sends, without real sound. */
final class OggSamples {
    private OggSamples() {
    }

    static byte[] join(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.write(part, 0, part.length);
        }
        return out.toByteArray();
    }

    static byte[] page(long granule, byte[] body) {
        int segments = body.length / 255 + 1;
        byte[] header = new byte[27 + segments];
        System.arraycopy("OggS".getBytes(StandardCharsets.US_ASCII), 0, header, 0, 4);
        for (int i = 0; i < 8; i++) {
            header[6 + i] = (byte) (granule >>> (8 * i));
        }
        header[26] = (byte) segments;
        for (int i = 0; i < segments; i++) {
            header[27 + i] = (byte) (i < segments - 1 ? 255 : body.length % 255);
        }
        return join(header, body);
    }

    static byte[] headers() {
        return join(page(0, "OpusHead........".getBytes(StandardCharsets.US_ASCII)),
                page(0, "OpusTags........".getBytes(StandardCharsets.US_ASCII)));
    }

    static byte[] sound(Random random, long granule) {
        byte[] body = new byte[random.nextInt(700) + 1];
        random.nextBytes(body);
        return page(granule, body);
    }

    /** One second in which Opus found no speech: 20 ms packets whose speech bit is off. */
    static byte[] silence(long granule) {
        byte[] body = new byte[50 * 3];
        byte[] header = new byte[27 + 50];
        System.arraycopy(page(granule, new byte[0]), 0, header, 0, 26);
        header[26] = 50;
        for (int i = 0; i < 50; i++) {
            header[27 + i] = 3;
            body[3 * i] = 9 << 3;
            body[3 * i + 1] = 0x2A;
        }
        return join(header, body);
    }

    static byte[] varint(long value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while ((value & ~0x7FL) != 0) {
            out.write((int) (value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write((int) value);
        return out.toByteArray();
    }

    static byte[] bytesField(int number, byte[] value) {
        return join(varint((long) number << 3 | 2), varint(value.length), value);
    }

    static byte[] numberField(int number, long value) {
        return join(varint((long) number << 3), varint(value));
    }

    /** Like an obfuscated protobuf message: only the signature of its method is known. */
    static final class Packet {
        private final byte[] message;

        Packet(byte[] message) {
            this.message = message;
        }

        @SuppressWarnings("unused")
        public void q(OutputStream out) throws IOException {
            out.write(message);
        }
    }

    static Packet audioPacket(byte[] sound) {
        return new Packet(join(numberField(1, 7), bytesField(4, bytesField(2, sound))));
    }
}
