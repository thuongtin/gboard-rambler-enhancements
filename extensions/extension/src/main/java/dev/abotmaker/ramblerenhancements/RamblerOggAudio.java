package dev.abotmaker.ramblerenhancements;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Takes the OggOpus recording out of the speech packets Gboard sends to Google.
 *
 * <p>The packets are protobuf messages with obfuscated names, so nothing here relies on a name: the
 * first packet with audio starts with an Ogg page, and the field that holds it is reused for the
 * packets after it.</p>
 */
final class RamblerOggAudio {
    private static final int MAX_DEPTH = 6;
    private static final int PAGE_HEADER = 27;
    private static final int OPUS_RATE = 48_000;
    private static final byte[] OPUS_HEAD = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd'};

    private RamblerOggAudio() {
    }

    /** Reads the packets of one recording, in order. Not thread-safe. */
    static final class PacketReader {
        /** Packets without audio that may come first, such as settings. */
        private static final int MAX_PACKETS_BEFORE_AUDIO = 8;

        private Method writer;
        private int[] audioPath;
        private int packetsBeforeAudio;

        /** The audio in this packet, or an empty array when it has none. */
        byte[] read(Object packet) {
            if (packet == null || failed()) {
                return new byte[0];
            }
            if (audioPath == null) {
                findAudio(packet);
                if (audioPath == null) {
                    packetsBeforeAudio++;
                    return new byte[0];
                }
            }
            byte[] message = serialize(packet, writer);
            byte[] audio = message == null ? null : fieldAt(message, audioPath);
            return audio == null ? new byte[0] : audio;
        }

        /** True when these packets don't hold audio in a form this class understands. */
        boolean failed() {
            return audioPath == null && packetsBeforeAudio >= MAX_PACKETS_BEFORE_AUDIO;
        }

        private void findAudio(Object packet) {
            for (Method candidate : serializers(packet.getClass())) {
                byte[] message = serialize(packet, candidate);
                int[] path = message == null ? null : pathToOgg(message);
                if (path != null) {
                    writer = candidate;
                    audioPath = path;
                    return;
                }
            }
        }
    }

    /** Methods that can turn a protobuf message into bytes: {@code byte[] x()} and {@code void x(OutputStream)}. */
    private static Set<Method> serializers(Class<?> type) {
        Set<Method> found = new LinkedHashSet<>();
        for (Class<?> cls = type; cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            for (Method method : cls.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers())
                        || Modifier.isAbstract(method.getModifiers())) {
                    continue;
                }
                Class<?>[] params = method.getParameterTypes();
                boolean returnsBytes = params.length == 0 && method.getReturnType() == byte[].class;
                boolean writesBytes = params.length == 1 && params[0] == OutputStream.class
                        && method.getReturnType() == void.class;
                if (returnsBytes || writesBytes) {
                    found.add(method);
                }
            }
        }
        return found;
    }

    private static byte[] serialize(Object packet, Method method) {
        try {
            method.setAccessible(true);
            if (method.getParameterTypes().length == 0) {
                return (byte[]) method.invoke(packet);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            method.invoke(packet, out);
            return out.toByteArray();
        } catch (Throwable unusable) {
            return null;
        }
    }

    // ---- Protobuf wire format ----

    private static final class Field {
        final int number;
        final int start;
        final int end;
        final boolean isBytes;

        Field(int number, int start, int end, boolean isBytes) {
            this.number = number;
            this.start = start;
            this.end = end;
            this.isBytes = isBytes;
        }
    }

    /** The field numbers that lead to the first field starting with an Ogg page, or null. */
    static int[] pathToOgg(byte[] message) {
        List<Integer> path = new ArrayList<>();
        if (message == null || !search(message, 0, message.length, 0, path)) {
            return null;
        }
        int[] result = new int[path.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = path.get(i);
        }
        return result;
    }

    private static boolean search(byte[] data, int start, int end, int depth, List<Integer> path) {
        List<Field> fields = parse(data, start, end);
        if (fields == null) {
            return false;
        }
        for (Field field : fields) {
            if (!field.isBytes) {
                continue;
            }
            path.add(field.number);
            if (isPageAt(data, field.start, field.end)
                    || (depth < MAX_DEPTH
                    && search(data, field.start, field.end, depth + 1, path))) {
                return true;
            }
            path.remove(path.size() - 1);
        }
        return false;
    }

    static byte[] fieldAt(byte[] message, int[] path) {
        int start = 0;
        int end = message.length;
        for (int number : path) {
            List<Field> fields = parse(message, start, end);
            if (fields == null) {
                return null;
            }
            Field next = null;
            for (Field field : fields) {
                if (field.isBytes && field.number == number) {
                    next = field;
                    break;
                }
            }
            if (next == null) {
                return null;
            }
            start = next.start;
            end = next.end;
        }
        return slice(message, start, end);
    }

    /** Null when the bytes are not one complete protobuf message. */
    private static List<Field> parse(byte[] data, int start, int end) {
        if (start >= end) {
            return Collections.emptyList();
        }
        List<Field> fields = new ArrayList<>();
        int[] at = {start};
        while (at[0] < end) {
            long tag = varint(data, at, end);
            long number = tag >>> 3;
            if (tag < 0 || number == 0 || number > 0x1FFFFFFF) {
                return null;
            }
            int from;
            switch ((int) (tag & 7)) {
                case 0:
                    from = at[0];
                    varint(data, at, end);
                    if (at[0] < 0) {
                        return null;
                    }
                    fields.add(new Field((int) number, from, at[0], false));
                    break;
                case 1:
                    at[0] += 8;
                    break;
                case 5:
                    at[0] += 4;
                    break;
                case 2:
                    long length = varint(data, at, end);
                    if (at[0] < 0 || length < 0 || length > end - at[0]) {
                        return null;
                    }
                    from = at[0];
                    at[0] += (int) length;
                    fields.add(new Field((int) number, from, at[0], true));
                    break;
                default:
                    return null;
            }
            if (at[0] > end) {
                return null;
            }
        }
        return fields;
    }

    /** Reads a varint and moves {@code at} past it. Sets {@code at} to -1 when it is cut off. */
    private static long varint(byte[] data, int[] at, int end) {
        long value = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (at[0] < 0 || at[0] >= end) {
                break;
            }
            byte b = data[at[0]++];
            value |= (long) (b & 0x7F) << shift;
            if (b >= 0) {
                return value;
            }
        }
        at[0] = -1;
        return -1;
    }

    // ---- Ogg pages ----

    private static boolean isPageAt(byte[] data, int start, int end) {
        return end - start >= 4 && data[start] == 'O' && data[start + 1] == 'g'
                && data[start + 2] == 'g' && data[start + 3] == 'S';
    }

    static boolean isOgg(byte[] audio) {
        return audio != null && isPageAt(audio, 0, audio.length);
    }

    /** Where the page at {@code start} ends, or -1 when it is not a complete page. */
    private static int pageEnd(byte[] audio, int start) {
        if (!isPageAt(audio, start, audio.length) || audio.length - start < PAGE_HEADER) {
            return -1;
        }
        int segments = audio[start + 26] & 0xFF;
        int end = start + PAGE_HEADER + segments;
        if (end > audio.length) {
            return -1;
        }
        for (int i = 0; i < segments; i++) {
            end += audio[start + PAGE_HEADER + i] & 0xFF;
        }
        return end > audio.length ? -1 : end;
    }

    private static long granule(byte[] audio, int start) {
        long value = 0;
        for (int i = 7; i >= 0; i--) {
            value = (value << 8) | (audio[start + 6 + i] & 0xFF);
        }
        return value;
    }

    /** The end of the last complete page. */
    static int wholePagesEnd(byte[] audio) {
        int at = 0;
        for (int next = pageEnd(audio, 0); next > 0; next = pageEnd(audio, at)) {
            at = next;
        }
        return at;
    }

    /** The end of the pages that describe the recording, or -1 when it is not Opus. */
    static int headerEnd(byte[] audio) {
        int at = 0;
        int next = pageEnd(audio, 0);
        if (next < 0 || !contains(audio, next, OPUS_HEAD)) {
            return -1;
        }
        while (next > 0 && granule(audio, at) == 0) {
            at = next;
            next = pageEnd(audio, at);
        }
        return at;
    }

    /** How much sound the complete pages between two page starts hold. */
    static long durationMs(byte[] audio, int from, int to) {
        long before = 0;
        long last = 0;
        int at = 0;
        while (at < to) {
            int next = pageEnd(audio, at);
            if (next < 0) {
                break;
            }
            long position = granule(audio, at);
            // -1 marks a page on which no packet ends.
            if (position >= 0) {
                if (at < from) {
                    before = position;
                }
                last = position;
            }
            at = next;
        }
        return Math.max(0, last - before) * 1000 / OPUS_RATE;
    }

    /**
     * True only when Opus marked every packet of a complete recording as having no speech. False
     * whenever that can't be read.
     */
    static boolean hasNoSpeech(byte[] audio) {
        int at = headerEnd(audio);
        if (at < 0 || wholePagesEnd(audio) != audio.length) {
            return false;
        }
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        boolean open = false;
        int packets = 0;
        while (at < audio.length) {
            int segments = audio[at + 26] & 0xFF;
            int from = at + PAGE_HEADER + segments;
            for (int i = 0; i < segments; i++) {
                int length = audio[at + PAGE_HEADER + i] & 0xFF;
                packet.write(audio, from, length);
                from += length;
                // A packet goes on until a segment that isn't full, even on the next page.
                open = length == 255;
                if (!open) {
                    if (!RamblerOpusPacket.hasNoSpeech(packet.toByteArray())) {
                        return false;
                    }
                    packet.reset();
                    packets++;
                }
            }
            at = from;
        }
        return packets > 0 && !open;
    }

    /** The pages between two page starts as a recording of their own. */
    static byte[] excerpt(byte[] audio, int headerEnd, int from, int to) {
        int start = Math.max(headerEnd, from);
        byte[] result = new byte[headerEnd + Math.max(0, to - start)];
        System.arraycopy(audio, 0, result, 0, headerEnd);
        System.arraycopy(audio, start, result, headerEnd, result.length - headerEnd);
        return result;
    }

    private static boolean contains(byte[] data, int end, byte[] wanted) {
        for (int i = 0; i + wanted.length <= end; i++) {
            int same = 0;
            while (same < wanted.length && data[i + same] == wanted[same]) {
                same++;
            }
            if (same == wanted.length) {
                return true;
            }
        }
        return false;
    }

    private static byte[] slice(byte[] data, int start, int end) {
        byte[] result = new byte[end - start];
        System.arraycopy(data, start, result, 0, result.length);
        return result;
    }
}
