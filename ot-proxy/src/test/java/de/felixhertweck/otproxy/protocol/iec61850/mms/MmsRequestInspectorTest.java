package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

import com.beanit.iec61850bean.internal.mms.asn1.MMSpdu;
import de.felixhertweck.otproxy.config.DirectionalActionConfig;
import de.felixhertweck.otproxy.config.Iec61850PointRuleConfig;
import de.felixhertweck.otproxy.config.ProxyConfig;
import de.felixhertweck.otproxy.config.RateLimitConfig;
import de.felixhertweck.otproxy.config.RulesConfig;
import de.felixhertweck.otproxy.config.ValueRangeConfig;
import de.felixhertweck.otproxy.core.model.WriteRequest;
import de.felixhertweck.otproxy.core.pipeline.RequestPipeline;
import de.felixhertweck.otproxy.core.rules.RuleEngine;
import org.junit.jupiter.api.Test;

class MmsRequestInspectorTest {

    private static final String POS = "XCBR1$CO$Pos";
    private static final String KEY = "RelayIEDPROT/XCBR1.Pos";

    private final List<WriteRequest> evaluated = new ArrayList<>();

    /** Result of feeding one PDU through the inspector. */
    private record Outcome(List<byte[]> upstream, List<byte[]> downstream) {
        boolean forwarded() {
            return !upstream.isEmpty();
        }

        MMSpdu response() {
            assertThat(downstream).hasSize(1);
            return MmsTestPdus.decode(downstream.get(0));
        }
    }

    // --- Operate ---

    @Test
    void allowedOperateIsForwardedByteIdentical() throws IOException {
        byte[] pdu =
                MmsTestPdus.write(7, POS + "$Oper", MmsTestPdus.control(MmsTestPdus.bool(true)));
        Outcome o = run(inspector(object(true, range(0, 1), null)), pdu);

        assertThat(o.upstream()).hasSize(1);
        assertThat(o.upstream().get(0)).isSameAs(pdu).isEqualTo(pdu);
        assertThat(o.downstream()).isEmpty();
        assertThat(evaluated).hasSize(1);
        assertThat(evaluated.get(0).target()).isEqualTo(KEY);
        assertThat(evaluated.get(0).value()).isEqualTo(1.0);
        assertThat(evaluated.get(0).sourceIp()).isEqualTo("10.1.2.3");
        assertThat(evaluated.get(0).protocol()).isEqualTo("iec61850");
    }

    @Test
    void operateDeniedWhenWriteNotAllowed() throws IOException {
        Outcome o = write(object(false, null, null), POS + "$Oper", MmsTestPdus.bool(true));
        assertDeniedWrite(o, 7, 1);
    }

    @Test
    void operateOnUnlistedObjectDeniedByDefault() throws IOException {
        Outcome o =
                run(
                        inspector(object(true, null, null)),
                        MmsTestPdus.write(
                                7,
                                "XCBR9$CO$Pos$Oper",
                                MmsTestPdus.control(MmsTestPdus.bool(true))));
        assertDeniedWrite(o, 7, 1);
    }

    @Test
    void operateValueOutOfRangeDenied() throws IOException {
        Outcome o = write(object(true, range(0, 1), null), POS + "$Oper", MmsTestPdus.integer(5));
        assertDeniedWrite(o, 7, 1);
    }

    @Test
    void ctlValTypesAreDecoded() throws IOException {
        MmsRequestInspector in = inspector(object(true, range(0, 10), null));
        assertThat(write(in, MmsTestPdus.integer(10)).forwarded()).isTrue();
        assertThat(write(in, MmsTestPdus.integer(11)).forwarded()).isFalse();
        assertThat(write(in, MmsTestPdus.integer(-1)).forwarded()).isFalse();
        assertThat(write(in, MmsTestPdus.unsigned(3)).forwarded()).isTrue();
        assertThat(write(in, MmsTestPdus.float32(5.5f)).forwarded()).isTrue();
        assertThat(write(in, MmsTestPdus.float32(50.5f)).forwarded()).isFalse();
        assertThat(write(in, MmsTestPdus.float64(9.25)).forwarded()).isTrue();
        assertThat(write(in, MmsTestPdus.float64(-0.5)).forwarded()).isFalse();
        // Dbpos "10" = on = 2
        assertThat(write(in, MmsTestPdus.bitString("10")).forwarded()).isTrue();
        assertThat(evaluated.get(evaluated.size() - 1).value()).isEqualTo(2.0);
    }

    @Test
    void bitStringIsInterpretedFirstBitMostSignificant() throws IOException {
        MmsRequestInspector in = inspector(object(true, range(0, 1), null));
        assertThat(write(in, MmsTestPdus.bitString("01")).forwarded()).isTrue(); // off = 1
        assertThat(write(in, MmsTestPdus.bitString("10")).forwarded()).isFalse(); // on = 2
        assertThat(write(in, MmsTestPdus.bitString("11")).forwarded()).isFalse(); // bad = 3
    }

    @Test
    void undecodableCtlValTypesAreDenied() throws IOException {
        // Even without a value range: if ctlVal cannot be decoded the request is denied.
        MmsRequestInspector in = inspector(object(true, null, null));
        assertThat(write(in, MmsTestPdus.visibleString("1")).forwarded()).isFalse();
        assertThat(write(in, MmsTestPdus.float32(Float.NaN)).forwarded()).isFalse();
        assertThat(write(in, MmsTestPdus.float32(Float.POSITIVE_INFINITY)).forwarded()).isFalse();
        assertThat(write(in, MmsTestPdus.bitString("")).forwarded()).isFalse();
        assertThat(evaluated).isEmpty();
        // Oper written as a non-structure.
        Outcome o =
                run(
                        inspector(object(true, null, null)),
                        MmsTestPdus.write(7, POS + "$Oper", MmsTestPdus.bool(true)));
        assertDeniedWrite(o, 7, 1);
    }

    @Test
    void operateIsRateLimited() throws IOException {
        MmsRequestInspector in = inspector(object(true, null, limit(1)));
        assertThat(write(in, MmsTestPdus.bool(true)).forwarded()).isTrue();
        assertDeniedWrite(write(in, MmsTestPdus.bool(true)), 7, 1);
    }

    // --- SBOw ---

    @Test
    void sbowAllowedAndNotCountedInRateLimit() throws IOException {
        MmsRequestInspector in = inspector(object(true, range(0, 1), limit(1)));
        for (int i = 0; i < 3; i++) {
            assertThat(sbow(in, MmsTestPdus.bool(true)).forwarded()).as("SBOw %d", i).isTrue();
        }
        // The whole rate-limit budget (1) is still available for the Operate...
        assertThat(write(in, MmsTestPdus.bool(true)).forwarded()).isTrue();
        // ...and now consumed.
        assertThat(write(in, MmsTestPdus.bool(true)).forwarded()).isFalse();
        // SBOw is still allowed after the Operate budget is exhausted.
        assertThat(sbow(in, MmsTestPdus.bool(true)).forwarded()).isTrue();
    }

    @Test
    void sbowValueOutOfRangeDenied() throws IOException {
        Outcome o = sbow(inspector(object(true, range(0, 1), null)), MmsTestPdus.integer(2));
        assertDeniedWrite(o, 7, 1);
    }

    @Test
    void sbowDeniedWhenWriteNotAllowed() throws IOException {
        assertDeniedWrite(sbow(inspector(object(false, null, null)), MmsTestPdus.bool(true)), 7, 1);
    }

    private Outcome sbow(
            MmsRequestInspector in, com.beanit.iec61850bean.internal.mms.asn1.Data ctlVal)
            throws IOException {
        return run(in, MmsTestPdus.write(7, POS + "$SBOw", MmsTestPdus.control(ctlVal)));
    }

    // --- Cancel ---

    @Test
    void cancelAllowedWheneverWriteAllowedIgnoringRangeAndRate() throws IOException {
        MmsRequestInspector in = inspector(object(true, range(5, 6), limit(1)));
        for (int i = 0; i < 3; i++) {
            Outcome o =
                    run(
                            in,
                            MmsTestPdus.write(
                                    7,
                                    POS + "$Cancel",
                                    MmsTestPdus.control(MmsTestPdus.bool(false))));
            assertThat(o.forwarded()).isTrue();
        }
    }

    @Test
    void cancelDeniedWhenWriteNotAllowed() throws IOException {
        Outcome o =
                run(
                        inspector(object(false, null, null)),
                        MmsTestPdus.write(
                                7, POS + "$Cancel", MmsTestPdus.control(MmsTestPdus.bool(false))));
        assertDeniedWrite(o, 7, 1);
    }

    // --- Select (read of SBO) ---

    @Test
    void selectAllowedIffWriteAllowedAndNotRateLimited() throws IOException {
        MmsRequestInspector allowed = inspector(object(true, range(5, 6), limit(1)));
        for (int i = 0; i < 3; i++) {
            Outcome o = run(allowed, MmsTestPdus.read(9, POS + "$SBO"));
            assertThat(o.forwarded()).isTrue();
        }
        Outcome denied =
                run(inspector(object(false, null, null)), MmsTestPdus.read(9, POS + "$SBO"));
        assertThat(denied.forwarded()).isFalse();
        MMSpdu response = denied.response();
        assertThat(response.getConfirmedResponsePDU().getInvokeID().intValue()).isEqualTo(9);
        var results =
                response.getConfirmedResponsePDU()
                        .getService()
                        .getRead()
                        .getListOfAccessResult()
                        .getAccessResult();
        assertThat(results).hasSize(1);
        assertThat(results.get(0).getFailure().longValue()).isEqualTo(3);
    }

    // --- Structural reads ---

    @Test
    void structuralReadsThatContainSboAreDenied() throws IOException {
        MmsRequestInspector in = inspector(object(true, null, null));
        for (String item : new String[] {"XCBR1", "XCBR1$CO", POS}) {
            Outcome o = run(in, MmsTestPdus.read(3, item));
            assertThat(o.forwarded()).as(item).isFalse();
            assertThat(o.response().getConfirmedResponsePDU()).as(item).isNotNull();
        }
    }

    @Test
    void otherReadsAreForwardedUnchanged() throws IOException {
        MmsRequestInspector in = inspector(object(false, null, null));
        for (String item :
                new String[] {"XCBR1$ST$Pos$stVal", "MMXU1$MX$TotW", "XCBR1$CF$Pos$ctlModel"}) {
            byte[] pdu = MmsTestPdus.read(3, item);
            Outcome o = run(in, pdu);
            assertThat(o.upstream()).as(item).hasSize(1);
            assertThat(o.upstream().get(0)).isEqualTo(pdu);
        }
    }

    @Test
    void coReadsOtherThanAnExactSelectAreDenied() throws IOException {
        // Even with allow_write: only LN$CO$DO$SBO is a permitted CO read (a Select).
        MmsRequestInspector in = inspector(object(true, null, null));
        assertThat(run(in, MmsTestPdus.read(3, POS + "$SBO")).forwarded()).isTrue();
        for (String item :
                new String[] {
                    POS + "$Oper",
                    POS + "$SBOw",
                    POS + "$Cancel",
                    POS + "$SBO$ctlVal",
                    // controllable sub-data object: would select on the IED, but has no rule key
                    "XCBR1$CO$Pos$Sub$SBO",
                    "XCBR1$CO$Pos$Sub$Oper"
                }) {
            Outcome o = run(in, MmsTestPdus.read(3, item));
            assertThat(o.forwarded()).as(item).isFalse();
            assertThat(
                            o.response()
                                    .getConfirmedResponsePDU()
                                    .getService()
                                    .getRead()
                                    .getListOfAccessResult()
                                    .getAccessResult()
                                    .get(0)
                                    .getFailure()
                                    .longValue())
                    .as(item)
                    .isEqualTo(3);
        }
    }

    @Test
    void identifiersWithNulOrOtherCharactersAreNeverForwarded() throws IOException {
        // A C-based IED stops at NUL: "...$SBO\0" would be a Select, "LLN0\0$ST$Mod" a whole-LN
        // read. Every identifier must be [A-Za-z0-9_$].
        MmsRequestInspector in = inspector(object(false, null, null));
        for (String item :
                new String[] {
                    POS + "$SBO\0",
                    "LLN0\0$ST$Mod",
                    "XCBR1$ST$Pos\0$stVal",
                    "XCBR1$ST$Pos stVal",
                    "XCBR1$ST$Pos\u00e9"
                }) {
            Outcome o = run(in, MmsTestPdus.read(3, item));
            assertDeniedError(o, 3);
        }
        Outcome domain = run(in, MmsTestPdus.read(3, MmsTestPdus.var("Relay\0IED", "LLN0$ST$Mod")));
        assertDeniedError(domain, 3);
        assertThat(evaluated).isEmpty();
    }

    @Test
    void writesCannotUseNulOrSubDataObjectPathsToReachControls() throws IOException {
        MmsRequestInspector in = inspector(object(false, null, null));
        for (String item : new String[] {POS + "$Oper\0", POS + "\0$Oper"}) {
            Outcome o =
                    run(
                            in,
                            MmsTestPdus.write(
                                    5, item, MmsTestPdus.control(MmsTestPdus.bool(true))));
            assertDeniedError(o, 5);
        }
        // SDO path: never mapped to the DO's rule, denied as "not a control attribute"
        MmsRequestInspector allowed = inspector(object(true, null, null));
        assertDeniedWrite(
                run(
                        allowed,
                        MmsTestPdus.write(
                                5,
                                "XCBR1$CO$Pos$Sub$Oper",
                                MmsTestPdus.control(MmsTestPdus.bool(true)))),
                5,
                1);
        assertThat(evaluated).isEmpty();
    }

    @Test
    void unsignedCtlValMustBeACanonicalUnsigned32() throws IOException {
        // "86 01 FF" is -1 in BER but 255 for an IED reading the octets as unsigned: malformed.
        MmsRequestInspector in = inspector(object(true, range(0, 1000), null));
        assertThat(write(in, MmsTestPdus.unsigned(255)).forwarded()).isTrue();
        assertThat(evaluated.get(evaluated.size() - 1).value()).isEqualTo(255.0);
        assertThat(write(in, MmsTestPdus.unsigned(-1)).forwarded()).isFalse();
        assertThat(write(in, MmsTestPdus.unsigned(-200)).forwarded()).isFalse();
        assertThat(write(in, MmsTestPdus.unsigned(1L << 32)).forwarded()).isFalse();
        MmsRequestInspector wide = inspector(object(true, range(-1e12, 1e12), null));
        assertThat(write(wide, MmsTestPdus.unsigned(0xFFFF_FFFFL)).forwarded()).isTrue();
        assertThat(write(wide, MmsTestPdus.unsigned(1L << 32)).forwarded()).isFalse();
    }

    @Test
    void booleanTrueEncodedAsFfIsAcceptedAndForwardedUnchangedOtherOctetsAreNot()
            throws IOException {
        // libiec61850 / DER encoders send TRUE as FF; iec61850bean re-encodes 01.
        MmsRequestInspector in = inspector(object(true, range(1, 1), null));
        byte[] canonical =
                MmsTestPdus.write(7, POS + "$Oper", MmsTestPdus.control(MmsTestPdus.bool(true)));
        byte[] ff = MmsTestPdus.withBooleanTrueAs(canonical, 0x83, 0xFF);
        Outcome o = run(in, ff);
        assertThat(o.upstream()).hasSize(1);
        assertThat(o.upstream().get(0)).isSameAs(ff);
        assertThat(evaluated.get(evaluated.size() - 1).value()).isEqualTo(1.0);
        // any other non-zero octet is not a tolerated encoding of TRUE: undecodable, denied
        for (int value : new int[] {0x80, 0x02}) {
            Outcome other = run(in, MmsTestPdus.withBooleanTrueAs(canonical, 0x83, value));
            assertThat(other.upstream()).as("TRUE as %02X", value).isEmpty();
            assertThat(other.downstream()).as("TRUE as %02X", value).hasSize(1);
        }
        // FALSE (00) is not affected: out of the range [1, 1]
        assertThat(write(in, MmsTestPdus.bool(false)).forwarded()).isFalse();
    }

    @Test
    void multiItemReadWithSelectDeniedAsAWhole() throws IOException {
        Outcome o =
                run(
                        inspector(object(false, null, null)),
                        MmsTestPdus.read(
                                4,
                                MmsTestPdus.var("MMXU1$MX$TotW"),
                                MmsTestPdus.var(POS + "$SBO")));
        assertThat(o.forwarded()).isFalse();
        var results =
                o.response()
                        .getConfirmedResponsePDU()
                        .getService()
                        .getRead()
                        .getListOfAccessResult()
                        .getAccessResult();
        assertThat(results).hasSize(2);
        assertThat(results).allSatisfy(r -> assertThat(r.getFailure().longValue()).isEqualTo(3));
    }

    // --- Writes that are never allowed ---

    @Test
    void writesToNonControlFunctionalConstraintsAreDenied() throws IOException {
        MmsRequestInspector in = inspector(object(true, null, null));
        for (String item :
                new String[] {
                    "XCBR1$SP$Pos$setVal",
                    "XCBR1$ST$Pos$stVal",
                    "XCBR1$CF$Pos$ctlModel",
                    "LLN0$BR$Rpt01$RptEna",
                    "XCBR1$SG$Pos$x",
                    "XCBR1$DC$Pos$d"
                }) {
            Outcome o = run(in, MmsTestPdus.write(5, item, MmsTestPdus.bool(true)));
            assertDeniedWrite(o, 5, 1);
        }
    }

    @Test
    void writesToOtherControlItemsAreDenied() throws IOException {
        MmsRequestInspector in = inspector(object(true, null, null));
        for (String item :
                new String[] {
                    POS + "$Oper$ctlVal",
                    POS + "$SBOw$ctlVal",
                    POS + "$SBO",
                    POS + "$Other",
                    POS,
                    "XCBR1$CO",
                    "XCBR1",
                    POS + "$Oper$origin$orCat",
                    "XCBR1$CO$Pos$Sub$Oper"
                }) {
            Outcome o =
                    run(
                            in,
                            MmsTestPdus.write(
                                    5, item, MmsTestPdus.control(MmsTestPdus.bool(true))));
            assertDeniedWrite(o, 5, 1);
        }
        assertThat(evaluated).isEmpty();
    }

    @Test
    void alternateAccessIsDenied() throws IOException {
        MmsRequestInspector in = inspector(object(true, null, null));
        Outcome w =
                run(
                        in,
                        MmsTestPdus.write(
                                6,
                                new com.beanit.iec61850bean.internal.mms.asn1.VariableDefs.SEQUENCE
                                        [] {MmsTestPdus.varWithAlternateAccess(POS + "$Oper")},
                                MmsTestPdus.control(MmsTestPdus.bool(true))));
        assertDeniedWrite(w, 6, 1);

        Outcome r =
                run(in, MmsTestPdus.read(6, MmsTestPdus.varWithAlternateAccess("MMXU1$MX$TotW")));
        assertThat(r.forwarded()).isFalse();
        assertThat(r.response().getConfirmedResponsePDU().getService().getRead()).isNotNull();
    }

    @Test
    void nonDomainSpecificNamesAreDenied() throws IOException {
        MmsRequestInspector in = inspector(object(true, null, null));
        Outcome w =
                run(
                        in,
                        MmsTestPdus.write(
                                6,
                                new com.beanit.iec61850bean.internal.mms.asn1.VariableDefs.SEQUENCE
                                        [] {MmsTestPdus.vmdSpecificVar("Oper")},
                                MmsTestPdus.control(MmsTestPdus.bool(true))));
        assertDeniedWrite(w, 6, 1);
        assertThat(run(in, MmsTestPdus.read(6, MmsTestPdus.vmdSpecificVar("x"))).forwarded())
                .isFalse();
    }

    @Test
    void namedVariableListIsDenied() throws IOException {
        MmsRequestInspector in = inspector(object(true, null, null));
        Outcome w =
                run(in, MmsTestPdus.writeNamedList(8, MmsTestPdus.control(MmsTestPdus.bool(true))));
        assertThat(w.forwarded()).isFalse();
        // No item list to answer item-wise: a ConfirmedError with the same invokeID.
        assertDeniedError(w, 8);

        Outcome r = run(in, MmsTestPdus.readNamedList(8));
        assertThat(r.forwarded()).isFalse();
        assertDeniedError(r, 8);
    }

    // --- Multi-item ---

    @Test
    void multiItemWriteDeniedAsAWholeIfAnyItemDenied() throws IOException {
        MmsRequestInspector in = inspector(object(true, range(0, 1), null));
        var vars =
                new com.beanit.iec61850bean.internal.mms.asn1.VariableDefs.SEQUENCE[] {
                    MmsTestPdus.var(POS + "$Oper"), MmsTestPdus.var("XCBR1$SP$Pos$setVal")
                };
        Outcome o =
                run(
                        in,
                        MmsTestPdus.write(
                                11,
                                vars,
                                MmsTestPdus.control(MmsTestPdus.bool(true)),
                                MmsTestPdus.bool(true)));
        assertDeniedWrite(o, 11, 2);
    }

    @Test
    void multiItemWriteForwardedWhenAllItemsAllowed() throws IOException {
        MmsRequestInspector in = inspector(object(true, range(0, 1), null));
        var vars =
                new com.beanit.iec61850bean.internal.mms.asn1.VariableDefs.SEQUENCE[] {
                    MmsTestPdus.var(POS + "$SBOw"), MmsTestPdus.var(POS + "$Oper")
                };
        byte[] pdu =
                MmsTestPdus.write(
                        11,
                        vars,
                        MmsTestPdus.control(MmsTestPdus.bool(true)),
                        MmsTestPdus.control(MmsTestPdus.bool(false)));
        Outcome o = run(in, pdu);
        assertThat(o.upstream()).hasSize(1);
        assertThat(o.upstream().get(0)).isEqualTo(pdu);
    }

    @Test
    void mismatchedVariableAndDataCountsAreDenied() throws IOException {
        Outcome o =
                run(
                        inspector(object(true, null, null)),
                        MmsTestPdus.write(
                                12,
                                new com.beanit.iec61850bean.internal.mms.asn1.VariableDefs.SEQUENCE
                                        [] {MmsTestPdus.var(POS + "$Oper")},
                                MmsTestPdus.control(MmsTestPdus.bool(true)),
                                MmsTestPdus.control(MmsTestPdus.bool(true))));
        assertDeniedWrite(o, 12, 1);
    }

    // --- Other services ---

    @Test
    void harmlessServicesAreForwardedUnchanged() throws IOException {
        byte[] pdu = MmsTestPdus.getNameList(2);
        Outcome o = run(inspector(object(false, null, null)), pdu);
        assertThat(o.upstream()).hasSize(1);
        assertThat(o.upstream().get(0)).isEqualTo(pdu);
    }

    @Test
    void stateChangingServicesAreDenied() throws IOException {
        MmsRequestInspector in = inspector(object(true, null, null));
        for (byte[] pdu :
                new byte[][] {
                    MmsTestPdus.defineNamedVariableList(21),
                    MmsTestPdus.deleteNamedVariableList(21),
                    MmsTestPdus.fileDelete(21)
                }) {
            Outcome o = run(in, pdu);
            assertThat(o.forwarded()).isFalse();
            assertDeniedError(o, 21);
        }
    }

    @Test
    void concludeIsForwarded() throws IOException {
        byte[] pdu = MmsTestPdus.conclude();
        Outcome o = run(inspector(object(false, null, null)), pdu);
        assertThat(o.upstream()).hasSize(1);
        assertThat(o.upstream().get(0)).isEqualTo(pdu);
    }

    // --- Undecodable ---

    @Test
    void undecodableBytesAreNeverForwarded() throws IOException {
        MmsRequestInspector in = inspector(object(true, null, null));
        byte[] valid =
                MmsTestPdus.write(7, POS + "$Oper", MmsTestPdus.control(MmsTestPdus.bool(true)));

        byte[] trailing = Arrays.copyOf(valid, valid.length + 3);
        byte[] truncated = Arrays.copyOf(valid, valid.length - 2);
        byte[] garbage = {0x01, 0x02, 0x03};
        byte[] empty = {};
        // Confirmed-Request, invokeID 7, unknown service [20]
        byte[] unknownService = {(byte) 0xA0, 0x05, 0x02, 0x01, 0x07, (byte) 0x94, 0x00};
        // Identify with trailing junk is not an Identify
        byte[] identifyWithJunk = {
            (byte) 0xA0, 0x07, 0x02, 0x01, 0x07, (byte) 0x82, 0x00, 0x05, 0x00
        };

        for (byte[] pdu :
                new byte[][] {
                    trailing, truncated, garbage, empty, unknownService, identifyWithJunk
                }) {
            Outcome o = run(in, pdu);
            assertThat(o.upstream()).isEmpty();
        }
        // Where an invokeID is recoverable the client gets an answer; it must not hang.
        assertDeniedError(run(in, unknownService), 7);
        assertDeniedError(run(in, identifyWithJunk), 7);
        assertThat(run(in, garbage).downstream()).isEmpty();
        assertThat(evaluated).isEmpty();
    }

    @Test
    void lengthIndefiniteOrNonMinimalEncodingsAreRejected() throws IOException {
        MmsRequestInspector in = inspector(object(true, null, null));
        byte[] valid =
                MmsTestPdus.write(7, POS + "$Oper", MmsTestPdus.control(MmsTestPdus.bool(true)));
        // Re-wrap the content of the outer [0] ConfirmedRequest in a long-form length (0x81 len).
        byte[] longForm = new byte[valid.length + 1];
        longForm[0] = valid[0];
        longForm[1] = (byte) 0x81;
        System.arraycopy(valid, 1, longForm, 2, valid.length - 1);
        assertThat(run(in, longForm).upstream()).isEmpty();
    }

    @Test
    void unconfirmedAndOtherPdusFromClientAreDropped() throws IOException {
        // Unconfirmed PDU ([3]) with empty content is not a valid PDU for the codec either way.
        byte[] unconfirmed = {(byte) 0xA3, 0x00};
        Outcome o = run(inspector(object(true, null, null)), unconfirmed);
        assertThat(o.upstream()).isEmpty();
    }

    // --- Helpers ---

    private Outcome write(
            Iec61850PointRuleConfig rule,
            String item,
            com.beanit.iec61850bean.internal.mms.asn1.Data ctlVal)
            throws IOException {
        return run(inspector(rule), MmsTestPdus.write(7, item, MmsTestPdus.control(ctlVal)));
    }

    private Outcome write(
            MmsRequestInspector in, com.beanit.iec61850bean.internal.mms.asn1.Data ctlVal)
            throws IOException {
        return run(in, MmsTestPdus.write(7, POS + "$Oper", MmsTestPdus.control(ctlVal)));
    }

    /**
     * Feeds one PDU through the inspector. A forwarded request is then completed by an IED error
     * response, so that its invokeID is free again (every forwarded request stays outstanding until
     * answered).
     */
    private static Outcome run(MmsRequestInspector inspector, byte[] pdu) throws IOException {
        List<byte[]> up = new ArrayList<>();
        List<byte[]> down = new ArrayList<>();
        inspector.onDownstreamPdu(pdu, up::add, down::add);
        if (!up.isEmpty()
                && MmsCodec.decode(up.get(0)) instanceof MmsCodec.ConfirmedRequest request) {
            inspector.onUpstreamPdu(
                    MmsCodec.serviceErrorDenied(request.invokeId(), "test"), b -> {}, b -> {});
        }
        return new Outcome(up, down);
    }

    private static void assertDeniedWrite(Outcome o, long invokeId, int items) {
        assertThat(o.forwarded()).as("must not reach the IED").isFalse();
        MMSpdu response = o.response();
        assertThat(response.getConfirmedResponsePDU()).isNotNull();
        assertThat(response.getConfirmedResponsePDU().getInvokeID().longValue())
                .isEqualTo(invokeId);
        var choices = response.getConfirmedResponsePDU().getService().getWrite().getCHOICE();
        assertThat(choices).hasSize(items);
        assertThat(choices)
                .allSatisfy(
                        c -> {
                            assertThat(c.getSuccess()).isNull();
                            assertThat(c.getFailure().longValue()).isEqualTo(3);
                        });
    }

    private static void assertDeniedError(Outcome o, long invokeId) {
        assertThat(o.upstream()).isEmpty();
        MMSpdu response = o.response();
        assertThat(response.getConfirmedErrorPDU()).isNotNull();
        assertThat(response.getConfirmedErrorPDU().getInvokeID().longValue()).isEqualTo(invokeId);
        assertThat(
                        response.getConfirmedErrorPDU()
                                .getServiceError()
                                .getErrorClass()
                                .getAccess()
                                .longValue())
                .isEqualTo(3);
    }

    private MmsRequestInspector inspector(Iec61850PointRuleConfig... objects) {
        DirectionalActionConfig defaultAction = new DirectionalActionConfig();
        defaultAction.setRead("DENY");
        defaultAction.setWrite("DENY");
        RulesConfig rules = new RulesConfig();
        rules.setDefaultAction(defaultAction);
        rules.setObjects(List.of(objects));
        ProxyConfig config = new ProxyConfig();
        config.setProtocol("iec61850");
        config.setRules(rules);
        RequestPipeline pipeline =
                new RequestPipeline(
                        new RuleEngine(config), List.of((req, result) -> evaluated.add(req)));
        return (MmsRequestInspector) new MmsRequestInspector(pipeline).forSession("10.1.2.3");
    }

    private static Iec61850PointRuleConfig object(
            boolean allowWrite, ValueRangeConfig range, RateLimitConfig write) {
        Iec61850PointRuleConfig c = new Iec61850PointRuleConfig();
        c.setReference(KEY);
        c.setAllowWrite(allowWrite);
        c.setValueRange(range);
        c.setWrite(write);
        return c;
    }

    private static ValueRangeConfig range(double min, double max) {
        ValueRangeConfig r = new ValueRangeConfig();
        r.setMin(min);
        r.setMax(max);
        return r;
    }

    private static RateLimitConfig limit(int maxRequests) {
        RateLimitConfig l = new RateLimitConfig();
        l.setMaxRequests(maxRequests);
        l.setPerMillis(60_000);
        return l;
    }
}
