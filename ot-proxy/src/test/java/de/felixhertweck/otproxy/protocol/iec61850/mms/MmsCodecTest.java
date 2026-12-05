package de.felixhertweck.otproxy.protocol.iec61850.mms;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Canonical-form checks of the codec: invokeIDs, BOOLEAN tolerance, identifiers, peeking. */
class MmsCodecTest {

    private static byte[] bytes(int... b) {
        byte[] out = new byte[b.length];
        for (int i = 0; i < b.length; i++) {
            out[i] = (byte) b[i];
        }
        return out;
    }

    @Test
    void unsigned32AcceptsOnlyCanonicalNonNegativeEncodings() {
        assertThat(MmsCodec.canonicalUnsigned32(bytes(0x00), 0, 1)).hasValue(0);
        assertThat(MmsCodec.canonicalUnsigned32(bytes(0x7F), 0, 1)).hasValue(127);
        assertThat(MmsCodec.canonicalUnsigned32(bytes(0x00, 0xFF), 0, 2)).hasValue(255);
        assertThat(MmsCodec.canonicalUnsigned32(bytes(0x00, 0x80), 0, 2)).hasValue(128);
        assertThat(MmsCodec.canonicalUnsigned32(bytes(0x00, 0xFF, 0xFF, 0xFF, 0xFF), 0, 5))
                .hasValue(0xFFFF_FFFFL);
        // FF / 80 alone are -1 / -128 in BER, not 255 / 128
        assertThat(MmsCodec.canonicalUnsigned32(bytes(0xFF), 0, 1)).isEmpty();
        assertThat(MmsCodec.canonicalUnsigned32(bytes(0x80), 0, 1)).isEmpty();
        // non-minimal, more than 32 bits, empty
        assertThat(MmsCodec.canonicalUnsigned32(bytes(0x00, 0x07), 0, 2)).isEmpty();
        assertThat(MmsCodec.canonicalUnsigned32(bytes(0x01, 0, 0, 0, 0), 0, 5)).isEmpty();
        assertThat(MmsCodec.canonicalUnsigned32(bytes(0, 0x80, 0, 0, 0, 0), 0, 6)).isEmpty();
        assertThat(MmsCodec.canonicalUnsigned32(bytes(), 0, 0)).isEmpty();
    }

    @Test
    void booleanToleranceIsLimitedToBooleanContentOctets() {
        // [3] BOOLEAN (Data.boolean) / [1] (moreFollows) inside a constructed TLV, TRUE as FF
        assertThat(
                        MmsCodec.sameExceptBooleanTrue(
                                bytes(0xA0, 0x03, 0x83, 0x01, 0xFF),
                                bytes(0xA0, 0x03, 0x83, 0x01, 0x01)))
                .isTrue();
        assertThat(
                        MmsCodec.sameExceptBooleanTrue(
                                bytes(0xA0, 0x03, 0x81, 0x01, 0xFF),
                                bytes(0xA0, 0x03, 0x81, 0x01, 0x01)))
                .isTrue();
        // only FF (DER) is tolerated besides the canonical 01: other non-zero octets are not
        for (int other : new int[] {0x80, 0x02, 0x7F, 0xFE}) {
            assertThat(
                            MmsCodec.sameExceptBooleanTrue(
                                    bytes(0xA0, 0x03, 0x83, 0x01, other),
                                    bytes(0xA0, 0x03, 0x83, 0x01, 0x01)))
                    .as("TRUE as %02X", other)
                    .isFalse();
        }
        // same diff under a tag that is no BOOLEAN in MMS ([5] = Data.integer/unsigned is [6])
        assertThat(
                        MmsCodec.sameExceptBooleanTrue(
                                bytes(0xA0, 0x03, 0x85, 0x01, 0xFF),
                                bytes(0xA0, 0x03, 0x85, 0x01, 0x01)))
                .isFalse();
        // re-encoding not 01, original zero, length not 1, constructed tag, diff in a length
        assertThat(
                        MmsCodec.sameExceptBooleanTrue(
                                bytes(0xA0, 0x03, 0x83, 0x01, 0xFF),
                                bytes(0xA0, 0x03, 0x83, 0x01, 0x02)))
                .isFalse();
        assertThat(
                        MmsCodec.sameExceptBooleanTrue(
                                bytes(0xA0, 0x03, 0x83, 0x01, 0x00),
                                bytes(0xA0, 0x03, 0x83, 0x01, 0x01)))
                .isFalse();
        assertThat(
                        MmsCodec.sameExceptBooleanTrue(
                                bytes(0xA0, 0x04, 0x83, 0x02, 0xFF, 0x00),
                                bytes(0xA0, 0x04, 0x83, 0x02, 0x01, 0x00)))
                .isFalse();
        assertThat(
                        MmsCodec.sameExceptBooleanTrue(
                                bytes(0xA0, 0x03, 0xA3, 0x01, 0xFF),
                                bytes(0xA0, 0x03, 0xA3, 0x01, 0x01)))
                .isFalse();
        assertThat(
                        MmsCodec.sameExceptBooleanTrue(
                                bytes(0xA0, 0x03, 0x83, 0x01, 0x01),
                                bytes(0xA0, 0x04, 0x83, 0x01, 0x01)))
                .isFalse();
        // inside a primitive OCTET STRING the same bytes are content, not a BOOLEAN TLV
        assertThat(
                        MmsCodec.sameExceptBooleanTrue(
                                bytes(0x89, 0x03, 0x83, 0x01, 0xFF),
                                bytes(0x89, 0x03, 0x83, 0x01, 0x01)))
                .isFalse();
        // indefinite length is never accepted
        assertThat(
                        MmsCodec.sameExceptBooleanTrue(
                                bytes(0xA0, 0x80, 0x83, 0x01, 0xFF, 0x00, 0x00),
                                bytes(0xA0, 0x80, 0x83, 0x01, 0x01, 0x00, 0x00)))
                .isFalse();
    }

    @Test
    void lengthChangesOfARealPduAreStillUndecodable() {
        byte[] valid =
                MmsTestPdus.write(
                        7, "XCBR1$CO$Pos$Oper", MmsTestPdus.control(MmsTestPdus.integer(1)));
        assertThat(MmsCodec.decode(valid)).isInstanceOf(MmsCodec.ConfirmedRequest.class);
        // a one-octet change outside BOOLEAN content (here the length of ctlVal) is rejected
        int at = indexOf(valid, 0x85, 0x01, 0x01) + 1;
        byte[] lengthChanged = valid.clone();
        lengthChanged[at] = 0x02;
        assertThat(MmsCodec.decode(lengthChanged)).isInstanceOf(MmsCodec.Undecodable.class);
    }

    @Test
    void identifiersAreRestrictedToTheIso9506CharacterSet() {
        assertThat(MmsCodec.isValidIdentifier("XCBR1$CO$Pos$SBO")).isTrue();
        assertThat(MmsCodec.isValidIdentifier("LD_1")).isTrue();
        for (String s : new String[] {"", "SBO\0", "a b", "a.b", "a/b", "é", "@ds"}) {
            assertThat(MmsCodec.isValidIdentifier(s)).as(s).isFalse();
        }
        assertThat(MmsReferenceMapper.fromMms("LD", "LLN0\0$ST$Mod")).isEmpty();
        assertThat(MmsReferenceMapper.fromMms("L$D", "LLN0$ST$Mod")).isEmpty();
    }

    @Test
    void peekReadsServiceTagAndRejectInvokeId() {
        var read = MmsCodec.peekUpstream(MmsTestPdus.readResponse(300));
        assertThat(read.kind()).isEqualTo(MmsCodec.UpstreamKind.CONFIRMED_RESPONSE);
        assertThat(read.invokeId()).hasValue(300);
        assertThat(read.serviceTag()).hasValue(MmsCodec.Service.READ.responseTag());

        var nameList =
                MmsCodec.peekUpstream(MmsCodec.nameListResponse(1, java.util.List.of(), false));
        assertThat(nameList.serviceTag()).hasValue(MmsCodec.Service.GET_NAME_LIST.responseTag());

        var reject = MmsCodec.peekUpstream(MmsTestPdus.reject(0xFFFF_FFFFL));
        assertThat(reject.kind()).isEqualTo(MmsCodec.UpstreamKind.REJECT);
        assertThat(reject.invokeId()).hasValue(0xFFFF_FFFFL);

        var own = MmsCodec.peekUpstream(MmsCodec.rejectInvalidInvokeId());
        assertThat(own.kind()).isEqualTo(MmsCodec.UpstreamKind.REJECT);
        assertThat(own.invokeId()).isEmpty();
    }

    private static int indexOf(byte[] b, int... pattern) {
        outer:
        for (int i = 0; i + pattern.length <= b.length; i++) {
            for (int k = 0; k < pattern.length; k++) {
                if ((b[i + k] & 0xFF) != pattern[k]) {
                    continue outer;
                }
            }
            return i;
        }
        throw new IllegalArgumentException("pattern not found");
    }
}
