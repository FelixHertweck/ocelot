package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.OptionalDouble;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Codec checks: invokeIDs, BOOLEAN re-encoding, identifiers, undecodable input. */
class MmsCodecTest {

    @Test
    void unsigned32AcceptsOnlyTheUnsigned32Range() {
        assertThat(MmsCodec.unsigned32(BigInteger.ZERO)).hasValue(0);
        assertThat(MmsCodec.unsigned32(BigInteger.valueOf(0xFFFF_FFFFL))).hasValue(0xFFFF_FFFFL);
        assertThat(MmsCodec.unsigned32(BigInteger.valueOf(-1))).isEmpty();
        assertThat(MmsCodec.unsigned32(BigInteger.valueOf(1L << 32))).isEmpty();
    }

    @Test
    void booleanTrueAsFfIsForwardedAsCanonical01() {
        byte[] canonical =
                MmsTestPdus.write(
                        7, "XCBR1$CO$Pos$Oper", MmsTestPdus.control(MmsTestPdus.bool(true)));
        byte[] ff = MmsTestPdus.withBooleanTrueAs(canonical, 0x83, 0xFF);
        assertThat(ff).isNotEqualTo(canonical);
        MmsCodec.Pdu decoded = MmsCodec.decode(ff);
        assertThat(decoded).isInstanceOf(MmsCodec.ConfirmedRequest.class);
        MmsCodec.ConfirmedRequest request = (MmsCodec.ConfirmedRequest) decoded;
        assertThat(request.encoded()).isEqualTo(canonical);
        assertThat(request.controlValues()).containsExactly(OptionalDouble.of(1));
    }

    @Test
    void canonicalRequestsAreForwardedAsReceived() {
        byte[] read = MmsTestPdus.read(0xFFFF_FFFFL, "XCBR1$ST$Pos");
        assertThat(((MmsCodec.ConfirmedRequest) MmsCodec.decode(read)).encoded()).isEqualTo(read);
        byte[] identify = MmsTestPdus.identify(3);
        assertThat(((MmsCodec.ConfirmedRequest) MmsCodec.decode(identify)).encoded())
                .isEqualTo(identify);
    }

    @Test
    void invalidInvokeIdsTrailingBytesAndBadIdentifiersAreUndecodable() {
        for (long id : new long[] {-1, -128, 1L << 32, 1L << 40}) {
            assertThat(MmsCodec.decode(MmsTestPdus.read(id, "XCBR1$ST$Pos")))
                    .as("invokeID %d", id)
                    .isInstanceOf(MmsCodec.Undecodable.class);
        }
        byte[] valid = MmsTestPdus.read(1, "XCBR1$ST$Pos");
        assertThat(MmsCodec.decode(Arrays.copyOf(valid, valid.length + 1)))
                .isInstanceOf(MmsCodec.Undecodable.class);
        assertThat(MmsCodec.decode(MmsTestPdus.read(1, "XCBR1$ST$Po s")))
                .isInstanceOf(MmsCodec.Undecodable.class);
        assertThat(MmsCodec.decode(MmsTestPdus.read(1, "XCBR1\0$ST$Pos")))
                .isInstanceOf(MmsCodec.Undecodable.class);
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
}
