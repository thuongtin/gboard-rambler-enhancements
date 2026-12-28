package dev.abotmaker.ramblerenhancements;

/** Reads what an Opus packet says about itself, without decoding the sound (RFC 6716). */
final class RamblerOpusPacket {
    private static final int[] SPEECH_FRAMES = {1, 1, 2, 3};

    private RamblerOpusPacket() {
    }

    /**
     * True when the encoder found no speech in any frame. Packets in the music mode (CELT) don't
     * tell, so they and damaged packets give false.
     */
    static boolean hasNoSpeech(byte[] packet) {
        if (packet.length == 0) {
            return false;
        }
        int[] at = {1};
        int end = packet.length;
        int count = 1;
        boolean ownLengths = false;
        switch (packet[0] & 3) {
            case 0:
                break;
            case 1:
                count = 2;
                break;
            case 2:
                count = 2;
                ownLengths = true;
                break;
            default:
                if (end < 2) {
                    return false;
                }
                int layout = packet[at[0]++] & 0xFF;
                count = layout & 0x3F;
                ownLengths = (layout & 0x80) != 0;
                if ((layout & 0x40) != 0) {
                    int more;
                    do {
                        if (at[0] >= end) {
                            return false;
                        }
                        more = packet[at[0]++] & 0xFF;
                        end -= more == 255 ? 254 : more;
                    } while (more == 255);
                }
        }
        if (count == 0) {
            return false;
        }
        int[] lengths = new int[count];
        int known = 0;
        for (int i = 0; ownLengths && i < count - 1; i++) {
            lengths[i] = frameLength(packet, at, end);
            if (lengths[i] < 0) {
                return false;
            }
            known += lengths[i];
        }
        int rest = end - at[0] - known;
        if (rest < 0 || (!ownLengths && rest % count != 0)) {
            return false;
        }
        if (ownLengths) {
            lengths[count - 1] = rest;
        }
        int from = at[0];
        for (int i = 0; i < count; i++) {
            int length = ownLengths ? lengths[i] : rest / count;
            if (!frameHasNoSpeech(packet, from, length)) {
                return false;
            }
            from += length;
        }
        return true;
    }

    private static int frameLength(byte[] packet, int[] at, int end) {
        if (at[0] >= end) {
            return -1;
        }
        int first = packet[at[0]++] & 0xFF;
        if (first < 252) {
            return first;
        }
        return at[0] >= end ? -1 : first + 4 * (packet[at[0]++] & 0xFF);
    }

    private static boolean frameHasNoSpeech(byte[] packet, int from, int length) {
        if (length <= 1) {
            // Nothing was sent for this frame, because there was nothing to hear.
            return true;
        }
        int mode = (packet[0] & 0xFF) >> 3;
        if (mode >= 16) {
            return false;
        }
        // Each channel starts with one speech bit per 20 ms, then one for a copy of earlier speech.
        int channels = (packet[0] & 4) == 0 ? 1 : 2;
        int bits = channels * ((mode < 12 ? SPEECH_FRAMES[mode & 3] : 1) + 1);
        return (packet[from] & 0xFF) >> (8 - bits) == 0;
    }
}
