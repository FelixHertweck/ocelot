package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

import com.beanit.iec61850bean.internal.mms.asn1.Data;
import com.beanit.iec61850bean.internal.mms.asn1.MMSpdu;
import de.felixhertweck.otproxy.config.DirectionalActionConfig;
import de.felixhertweck.otproxy.config.Iec61850PointRuleConfig;
import de.felixhertweck.otproxy.config.Iec61850ServicesConfig;
import de.felixhertweck.otproxy.config.ProxyConfig;
import de.felixhertweck.otproxy.config.RateLimitConfig;
import de.felixhertweck.otproxy.config.RulesConfig;
import de.felixhertweck.otproxy.config.ValueRangeConfig;
import de.felixhertweck.otproxy.core.pipeline.RequestPipeline;
import de.felixhertweck.otproxy.core.rules.RuleEngine;
import org.junit.jupiter.api.Test;

/**
 * Case-insensitivity, multi-item rate limiting, Identify/Status, read and service policy. Requests
 * only: the inspector never sees (or changes) what the IED answers.
 */
class MmsPolicyInspectorTest {

    private static final String LD = MmsTestPdus.LD;
    private static final String XCBR = LD + "/XCBR1.Pos";
    private static final String XCBR2 = LD + "/XCBR2.Pos";

    /** What came out of one interceptor call. */
    private static final class Io {
        final List<byte[]> up = new ArrayList<>();
        final List<byte[]> down = new ArrayList<>();

        MMSpdu response() {
            assertThat(down).hasSize(1);
            return MmsTestPdus.decode(down.get(0));
        }

        boolean forwarded() {
            return !up.isEmpty();
        }
    }

    @Test
    void selectIsRecognisedInAnyCase() throws IOException {
        MmsRequestInspector denied = inspector(rules("ALLOW", null, object(XCBR, false)));
        MmsRequestInspector allowed = inspector(rules("ALLOW", null, object(XCBR, true)));
        for (String item :
                new String[] {"XCBR1$CO$Pos$sbo", "XCBR1$co$Pos$SBO", "XCBR1$Co$Pos$Sbo"}) {
            Io d = down(denied, MmsTestPdus.read(5, item));
            assertThat(d.forwarded()).as(item).isFalse();
            assertThat(failureCodes(d)).as(item).containsExactly(3L);
            assertThat(down(allowed, MmsTestPdus.read(5, item)).forwarded()).as(item).isTrue();
        }
    }

    @Test
    void ruleKeysAreResolvedCaseInsensitively() throws IOException {
        // Under default write ALLOW a differently spelled key must not escape the object's rule.
        Iec61850PointRuleConfig denied = object(XCBR, false);
        MmsRequestInspector in = inspector(rules("ALLOW", "ALLOW", null, denied));
        Data ctl = MmsTestPdus.control(MmsTestPdus.bool(true));
        for (String item :
                new String[] {"XCBR1$CO$pos$Oper", "xcbr1$CO$POS$Oper", "XCBR1$CO$Pos$Oper"}) {
            assertThat(down(in, MmsTestPdus.write(5, item, ctl)).forwarded()).as(item).isFalse();
            assertThat(down(in, MmsTestPdus.read(5, "XCBR1$CO$pos$SBO")).forwarded()).isFalse();
        }
        assertThat(
                        down(
                                        in,
                                        MmsTestPdus.write(
                                                5,
                                                new com.beanit.iec61850bean.internal.mms.asn1
                                                                .VariableDefs.SEQUENCE[] {
                                                    MmsTestPdus.var(
                                                            LD.toLowerCase(), "XCBR1$CO$Pos$Oper")
                                                },
                                                ctl))
                                .forwarded())
                .isFalse();
        // evaluated against the configured spelling
        assertThat(evaluated)
                .allSatisfy(
                        r ->
                                assertThat(
                                                ((de.felixhertweck.otproxy.core.model.WriteRequest)
                                                                r)
                                                        .target())
                                        .isEqualTo(XCBR));

        // value range and rate limit follow the object as well, whatever the spelling
        Iec61850PointRuleConfig limited = object(XCBR, true);
        limited.setValueRange(range(0, 0));
        limited.setWrite(limit(1));
        MmsRequestInspector lim = inspector(rules("ALLOW", "ALLOW", null, limited));
        assertThat(down(lim, MmsTestPdus.write(6, "xcbr1$CO$pos$Oper", ctl)).forwarded())
                .isFalse(); // out of range
        Data off = MmsTestPdus.control(MmsTestPdus.bool(false));
        assertThat(down(lim, MmsTestPdus.write(6, "XCBR1$CO$Pos$Oper", off)).forwarded()).isTrue();
        assertThat(down(lim, MmsTestPdus.write(6, "XCBR1$co$POS$oper", off)).forwarded())
                .isFalse(); // same rate-limit window
    }

    @Test
    void structuralCoReadsAreDeniedInAnyCase() throws IOException {
        MmsRequestInspector in = inspector(rules("ALLOW", null, object(XCBR, true)));
        for (String item : new String[] {"XCBR1$co", "XCBR1$Co$Pos", "XCBR1"}) {
            assertThat(down(in, MmsTestPdus.read(5, item)).forwarded()).as(item).isFalse();
        }
    }

    @Test
    void controlWritesAreRecognisedInAnyCase() throws IOException {
        Iec61850PointRuleConfig rule = object(XCBR, true);
        rule.setValueRange(range(0, 0));
        MmsRequestInspector in = inspector(rules("ALLOW", null, rule));
        for (String item :
                new String[] {"XCBR1$co$Pos$oper", "XCBR1$Co$Pos$OPER", "XCBR1$CO$Pos$sbow"}) {
            // value 1 is out of range: must be denied exactly like the canonical spelling
            Io bad =
                    down(
                            in,
                            MmsTestPdus.write(
                                    6, item, MmsTestPdus.control(MmsTestPdus.bool(true))));
            assertThat(bad.forwarded()).as(item).isFalse();
            Io good =
                    down(
                            in,
                            MmsTestPdus.write(
                                    6, item, MmsTestPdus.control(MmsTestPdus.bool(false))));
            assertThat(good.forwarded()).as(item).isTrue();
        }
        Io cancel =
                down(
                        inspector(rules("ALLOW", null, object(XCBR, false))),
                        MmsTestPdus.write(
                                6,
                                "XCBR1$cO$Pos$CANCEL",
                                MmsTestPdus.control(MmsTestPdus.bool(false))));
        assertThat(cancel.forwarded()).isFalse();
    }

    @Test
    void nonControlWritesAreDeniedInAnyCase() throws IOException {
        MmsRequestInspector in = inspector(rules("ALLOW", null, object(XCBR, true)));
        for (String item : new String[] {"XCBR1$cf$Pos$ctlModel", "XCBR1$CO$Pos$Other"}) {
            assertThat(down(in, MmsTestPdus.write(6, item, MmsTestPdus.integer(1))).forwarded())
                    .as(item)
                    .isFalse();
        }
    }

    // ---------------------------------------------------------------- R2: two-pass multi-item

    @Test
    void deniedMultiItemWriteDoesNotConsumeRateLimitBudget() throws IOException {
        Iec61850PointRuleConfig limited = object(XCBR, true);
        limited.setWrite(limit(1));
        MmsRequestInspector in = inspector(rules("ALLOW", null, limited, object(XCBR2, false)));
        Data ctl = MmsTestPdus.control(MmsTestPdus.bool(true));
        byte[] multi =
                MmsTestPdus.write(
                        8,
                        new com.beanit.iec61850bean.internal.mms.asn1.VariableDefs.SEQUENCE[] {
                            MmsTestPdus.var("XCBR1$CO$Pos$Oper"),
                            MmsTestPdus.var("XCBR2$CO$Pos$Oper")
                        },
                        ctl,
                        MmsTestPdus.control(MmsTestPdus.bool(true)));
        Io denied = down(in, multi);
        assertThat(denied.forwarded()).isFalse();
        assertThat(denied.response().getConfirmedResponsePDU().getService().getWrite().getCHOICE())
                .hasSize(2);
        // The single token of XCBR1 is still there...
        assertThat(down(in, MmsTestPdus.write(9, "XCBR1$CO$Pos$Oper", ctl)).forwarded()).isTrue();
        // ...and now used.
        assertThat(down(in, MmsTestPdus.write(10, "XCBR1$CO$Pos$Oper", ctl)).forwarded()).isFalse();
    }

    // ---------------------------------------------------------------- R3: Identify / Status

    @Test
    void identifyAndStatusAreForwardedUnchanged() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null));
        for (byte[] pdu : new byte[][] {MmsTestPdus.identify(3), MmsTestPdus.status(4)}) {
            Io io = down(in, pdu);
            assertThat(io.up).hasSize(1);
            assertThat(io.up.get(0)).isSameAs(pdu);
            assertThat(io.down).isEmpty();
        }
    }

    @Test
    void identifyShapedPdusWithExtraContentAreDenied() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null));
        byte[] wrongLength = {(byte) 0xA0, 0x05, 0x02, 0x01, 0x07, (byte) 0x82, 0x01, 0x00};
        byte[] negativeInvokeId = {(byte) 0xA0, 0x05, 0x02, 0x01, (byte) 0xF0, (byte) 0x82, 0x00};
        for (byte[] pdu : new byte[][] {wrongLength, negativeInvokeId}) {
            assertThat(down(in, pdu).forwarded()).isFalse();
        }
    }

    // ---------------------------------------------------------------- Read policy: items

    @Test
    void readsOfHiddenLogicalNodesAreDeniedAsNonExistent() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        assertThat(down(in, MmsTestPdus.read(1, "XCBR1$ST$Pos$stVal")).forwarded()).isTrue();
        assertThat(down(in, MmsTestPdus.read(1, "xcbr1$ST$Pos$stVal")).forwarded()).isTrue();
        assertThat(down(in, MmsTestPdus.read(1, "LLN0$ST$Mod")).forwarded()).isTrue();
        assertThat(down(in, MmsTestPdus.read(1, "LPHD1$ST$PhyHealth")).forwarded()).isTrue();

        Io hidden = down(in, MmsTestPdus.read(1, "MMXU1$MX$TotW"));
        assertThat(hidden.forwarded()).isFalse();
        assertThat(failureCodes(hidden)).containsExactly(10L);

        // A hidden item in a multi-item read denies the whole read; the allowed item gets 3.
        Io mixed =
                down(
                        in,
                        MmsTestPdus.read(
                                2,
                                MmsTestPdus.var("XCBR1$ST$Pos$stVal"),
                                MmsTestPdus.var("MMXU1$MX$TotW")));
        assertThat(mixed.forwarded()).isFalse();
        assertThat(failureCodes(mixed)).containsExactly(3L, 10L);
    }

    @Test
    void nothingIsHiddenWhenDefaultReadIsAllow() throws IOException {
        MmsRequestInspector in = inspector(rules("ALLOW", null));
        assertThat(down(in, MmsTestPdus.read(1, "MMXU1$MX$TotW")).forwarded()).isTrue();
    }

    @Test
    void readRateLimitIsAppliedPerItemAndNotConsumedByDeniedReads() throws IOException {
        Iec61850PointRuleConfig rule = object(XCBR, false, true);
        rule.setRead(limit(2));
        MmsRequestInspector in = inspector(rules("DENY", null, rule));
        // A read denied for another reason does not use up budget
        Io structural =
                down(
                        in,
                        MmsTestPdus.read(
                                1,
                                MmsTestPdus.var("XCBR1$ST$Pos$stVal"),
                                MmsTestPdus.var("MMXU1$MX$TotW")));
        assertThat(structural.forwarded()).isFalse();
        assertThat(down(in, MmsTestPdus.read(2, "XCBR1$ST$Pos$stVal")).forwarded()).isTrue();
        assertThat(down(in, MmsTestPdus.read(3, "XCBR1$ST$Pos$q")).forwarded()).isTrue();
        Io limited = down(in, MmsTestPdus.read(4, "XCBR1$ST$Pos$t"));
        assertThat(limited.forwarded()).isFalse();
        assertThat(failureCodes(limited)).containsExactly(3L);
    }

    // ---------------------------------------------------------------- Attributes

    @Test
    void dynamicDataSetsAreDeniedByDefaultAndAllowedWhenEnabled() throws IOException {
        MmsRequestInspector denied = inspector(rules("ALLOW", null));
        for (byte[] pdu :
                new byte[][] {
                    MmsTestPdus.defineNamedVariableList(30), MmsTestPdus.deleteNamedVariableList(30)
                }) {
            Io io = down(denied, pdu);
            assertThat(io.forwarded()).isFalse();
            assertThat(accessErrorCode(io)).isEqualTo(3);
        }
        MmsRequestInspector allowed = inspector(rules("ALLOW", services(false, true, false)));
        for (byte[] pdu :
                new byte[][] {
                    MmsTestPdus.defineNamedVariableList(30), MmsTestPdus.deleteNamedVariableList(30)
                }) {
            assertThat(down(allowed, pdu).forwarded()).isTrue();
        }
    }

    @Test
    void fileServicesAreDeniedByDefaultAndAllowedWhenEnabledExceptDelete() throws IOException {
        byte[][] files = {
            MmsTestPdus.fileDirectory(40),
            MmsTestPdus.fileOpen(40),
            MmsTestPdus.fileRead(40),
            MmsTestPdus.fileClose(40)
        };
        MmsRequestInspector denied = inspector(rules("ALLOW", null));
        for (byte[] pdu : files) {
            assertThat(down(denied, pdu).forwarded()).isFalse();
        }
        MmsRequestInspector allowed = inspector(rules("ALLOW", services(false, false, true)));
        for (byte[] pdu : files) {
            assertThat(down(allowed, pdu).forwarded()).isTrue();
        }
        assertThat(down(allowed, MmsTestPdus.fileDelete(40)).forwarded()).isFalse();
    }

    @Test
    void reportControlWritesAreDeniedByDefault() throws IOException {
        MmsRequestInspector in = inspector(rules("ALLOW", null));
        for (String item :
                new String[] {
                    "LLN0$BR$brcb01$RptEna", "LLN0$RP$urcb01$RptEna", "LLN0$br$brcb01$GI"
                }) {
            Io io = down(in, MmsTestPdus.write(41, item, MmsTestPdus.bool(true)));
            assertThat(io.forwarded()).as(item).isFalse();
            assertThat(failureCodes(io)).as(item).containsExactly(3L);
        }
    }

    @Test
    void invokeIdsOutsideUnsigned32AreRejectedNotForwarded() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        // -1 ("02 01 FF", which the response side would have read as 255), -128 ("02 01 80"),
        // another negative, 2^32 (5 octets) and 2^40 (6 octets; formerly a leaked entry)
        for (long id : new long[] {-1, -128, -70000, 1L << 32, 1L << 40}) {
            for (byte[] pdu :
                    new byte[][] {
                        MmsTestPdus.getNameList(id, 0, LD, null),
                        MmsTestPdus.read(id, "XCBR1$ST$Pos")
                    }) {
                Io io = send(in, pdu);
                assertThat(io.forwarded()).as("invokeID %d", id).isFalse();
                MMSpdu reply = io.response();
                assertThat(reply.getRejectPDU()).as("invokeID %d", id).isNotNull();
                assertThat(reply.getRejectPDU().getOriginalInvokeID()).isNull();
                assertThat(
                                reply.getRejectPDU()
                                        .getRejectReason()
                                        .getConfirmedRequestPDU()
                                        .intValue())
                        .isEqualTo(3);
            }
        }
        // nothing is outstanding: the whole Unsigned32 range is still usable
        assertThat(send(in, MmsTestPdus.read(0xFFFF_FFFFL, "XCBR1$ST$Pos")).forwarded()).isTrue();
    }

    @Test
    void identifyWithNonCanonicalInvokeIdIsRejected() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null));
        byte[] padded = {(byte) 0xA0, 0x06, 0x02, 0x02, 0x00, 0x07, (byte) 0x82, 0x00};
        Io io = send(in, padded);
        assertThat(io.forwarded()).isFalse();
        assertThat(io.response().getRejectPDU()).isNotNull();
        byte[] high = {(byte) 0xA0, 0x06, 0x02, 0x02, 0x00, (byte) 0xF0, (byte) 0x82, 0x00};
        assertThat(send(in, high).up).containsExactly(high);
    }

    // ---------------------------------------------------------------- Name lists

    // ---------------------------------------------------------------- Reads, request side only

    @Test
    void unsetDefaultActionFailsSafeToDeny() {
        MmsReadPolicy policy = MmsReadPolicy.from(new RulesConfig());
        assertThat(policy.defaultAllows()).isFalse();
        assertThat(policy.isLnReadable(LD, "MMXU1")).isFalse();
        assertThat(policy.isLnReadable(LD, "LLN0")).isTrue();
    }

    @Test
    void structureServicesAreForwardedUnchangedEvenWhenReadsAreDenied() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        byte[][] requests = {
            MmsTestPdus.getNameList(1), // logical device list
            MmsTestPdus.getNameList(2, 0, LD, null),
            MmsTestPdus.getNameList(3, 0, LD, "MMXU1"), // continueAfter is not inspected
            MmsTestPdus.getNameList(4, 2, LD, null), // data set names
            MmsTestPdus.getVariableAccessAttributes(5, LD, "MMXU1$MX"),
            MmsTestPdus.getVariableAccessAttributes(6, LD, "XCBR1$CF"),
            MmsTestPdus.getVariableAccessAttributes(7, LD, "XCBR1$CO$Pos"),
            MmsTestPdus.getNamedVariableListAttributes(8, LD, "MMXU1$DS1"),
            MmsTestPdus.identify(9),
            MmsTestPdus.status(10)
        };
        for (byte[] pdu : requests) {
            Io io = send(in, pdu);
            assertThat(io.up).hasSize(1);
            assertThat(io.up.get(0)).isSameAs(pdu);
            assertThat(io.down).isEmpty();
        }
        assertThat(evaluated).isEmpty();
    }

    @Test
    void identifiersOutsideTheCharacterSetAreDeniedInForwardedServices() throws IOException {
        MmsRequestInspector in = inspector(rules("ALLOW", null));
        for (byte[] pdu :
                new byte[][] {
                    MmsTestPdus.getNameList(34, 0, LD, "XCBR1\0"),
                    MmsTestPdus.getVariableAccessAttributes(35, LD, "XCBR1$CO$Pos\0"),
                    MmsTestPdus.getNamedVariableListAttributes(36, "Relay IED", "LLN0$Ds")
                }) {
            Io io = send(in, pdu);
            assertThat(io.forwarded()).isFalse();
            assertThat(accessErrorCode(io)).isEqualTo(3);
        }
    }

    @Test
    void dataSetReadFollowsTheReadDefault() throws IOException {
        byte[] read = MmsTestPdus.readNamedList(50);
        Io allowed = send(inspector(rules("ALLOW", null)), read);
        assertThat(allowed.up).hasSize(1);
        assertThat(allowed.up.get(0)).isSameAs(read);

        // members unknown: denied with a service error under the DENY default
        Io denied = send(inspector(rules("DENY", null, object(XCBR, false, true))), read);
        assertThat(denied.forwarded()).isFalse();
        assertThat(accessErrorCode(denied)).isEqualTo(3);
        assertThat(denied.response().getConfirmedErrorPDU().getInvokeID().longValue())
                .isEqualTo(50);

        // writing through a data set is never allowed
        MmsRequestInspector in = inspector(rules("ALLOW", "ALLOW", null));
        Io write =
                send(
                        in,
                        MmsTestPdus.writeNamedList(
                                51, MmsTestPdus.control(MmsTestPdus.bool(true))));
        assertThat(write.forwarded()).isFalse();
        assertThat(accessErrorCode(write)).isEqualTo(3);
    }

    @Test
    void deniedReadsAreAnsweredWithTheSameInvokeIdInCanonicalForm() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null));
        for (long id : new long[] {0, 0x80, 0xFF, 0x8000_0000L, 0xFFFF_FFFFL}) {
            Io io = send(in, MmsTestPdus.read(id, "MMXU1$MX$TotW"));
            assertThat(io.forwarded()).isFalse();
            assertThat(io.response().getConfirmedResponsePDU().getInvokeID().longValue())
                    .isEqualTo(id);
        }
    }

    // ---------------------------------------------------------------- Control set-up reads

    @Test
    void selectFollowsAllowWriteAloneAndOtherCoReadsAreDenied() throws IOException {
        // allow_write without allow_read under read DENY
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, true, false)));
        assertThat(send(in, MmsTestPdus.read(40, "XCBR1$CO$Pos$SBO")).forwarded()).isTrue();
        for (String item : new String[] {"XCBR1$CO$Pos$Oper", "XCBR1$CO$Pos"}) {
            Io io = send(in, MmsTestPdus.read(41, item));
            assertThat(io.forwarded()).as(item).isFalse();
            assertThat(failureCodes(io)).as(item).containsExactly(3L);
        }
        // a denied Select is access-denied, as everywhere
        Io other = send(in, MmsTestPdus.read(42, "XCBR2$CO$Pos$SBO"));
        assertThat(other.forwarded()).isFalse();
        assertThat(failureCodes(other)).containsExactly(3L);
    }

    @Test
    void ctlModelReadNeedsAllowReadButTypeLookupAlwaysPasses() throws IOException {
        // what libiec61850's ControlObjectClient_create asks: ctlModel, then the type of LN$CO$DO
        for (boolean allowRead : new boolean[] {true, false}) {
            MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, true, allowRead)));
            Io ctlModel = send(in, MmsTestPdus.read(90, "XCBR1$CF$Pos$ctlModel"));
            assertThat(ctlModel.forwarded()).as("allow_read %s", allowRead).isEqualTo(allowRead);
            if (!allowRead) {
                assertThat(failureCodes(ctlModel)).containsExactly(10L);
            }
            for (String item : new String[] {"XCBR1$CO$Pos", "XCBR1$CO$Pos$Oper"}) {
                assertThat(
                                send(in, MmsTestPdus.getVariableAccessAttributes(91, LD, item))
                                        .forwarded())
                        .as(item)
                        .isTrue();
            }
        }
        // set-up lookups are not control requests: no write violation is reported for them
        assertThat(evaluated).isEmpty();
    }

    // ---------------------------------------------------------------- Services as switches

    @Test
    void reportControlWritesPassAsAWholeWhenAllowed() throws IOException {
        MmsRequestInspector in =
                inspector(rules("DENY", services(true, false, false), object(XCBR, false, true)));
        for (String item :
                new String[] {
                    "LLN0$BR$brcb01$RptEna",
                    "XCBR1$RP$urcb01$RptEna",
                    "MMXU1$RP$urcb01$RptEna", // no allow_read needed
                    "LLN0$RP$urcb01$DatSet", // no data set special case
                    "LLN0$BR$brcb01"
                }) {
            assertThat(send(in, MmsTestPdus.write(42, item, MmsTestPdus.bool(true))).forwarded())
                    .as(item)
                    .isTrue();
        }
        // other FCs stay denied even with allow_reports
        assertThat(
                        send(in, MmsTestPdus.write(44, "LLN0$SP$x$y", MmsTestPdus.bool(true)))
                                .forwarded())
                .isFalse();
        assertThat(evaluated).isEmpty();
    }

    @Test
    void definingADataSetOnlyDeniesControlSafetyViolations() throws IOException {
        MmsRequestInspector in =
                inspector(rules("DENY", services(false, true, false), object(XCBR, false, true)));
        var name = MmsTestPdus.domainName(LD, "LLN0$New");
        for (var listName :
                new Object[] {name, MmsTestPdus.aaName("New"), MmsTestPdus.vmdName("New")}) {
            for (String member :
                    new String[] {"XCBR1$ST$Pos", "MMXU1$MX$TotW", "XCBR1$CF$Pos$ctlModel"}) {
                assertThat(
                                send(
                                                in,
                                                MmsTestPdus.defineNamedVariableList(
                                                        60,
                                                        (com.beanit.iec61850bean.internal.mms.asn1
                                                                        .ObjectName)
                                                                listName,
                                                        member))
                                        .forwarded())
                        .as(member)
                        .isTrue();
            }
        }
        for (String member :
                new String[] {
                    "XCBR1", // whole LN (structural, contains SBO)
                    "XCBR1$CO$Pos", // structural CO
                    "XCBR1$CO$Pos$SBO", // control objects are never members
                    "xcbr1$co$pos$sbo",
                    "XCBR1$ST$Pos\0" // invalid identifier
                }) {
            Io io = send(in, MmsTestPdus.defineNamedVariableList(61, name, member));
            assertThat(io.forwarded()).as(member).isFalse();
            assertThat(accessErrorCode(io)).as(member).isEqualTo(3);
        }
        // one bad member denies the whole Define
        assertThat(
                        send(
                                        in,
                                        MmsTestPdus.defineNamedVariableList(
                                                62, name, "XCBR1$ST$Pos", "XCBR1$CO$Pos$SBO"))
                                .forwarded())
                .isFalse();
        assertThat(evaluated).isEmpty(); // no Select was evaluated for the SBO member
    }

    @Test
    void deleteNamedVariableListIsAPlainSwitch() throws IOException {
        var visible = MmsTestPdus.domainName(LD, "XCBR1$DS");
        MmsRequestInspector denied = inspector(rules("DENY", null, object(XCBR, false, true)));
        assertThat(send(denied, MmsTestPdus.deleteNamedVariableList(70, 0L, visible)).forwarded())
                .isFalse();

        MmsRequestInspector in =
                inspector(rules("DENY", services(false, true, false), object(XCBR, false, true)));
        assertThat(send(in, MmsTestPdus.deleteNamedVariableList(70, 0L, visible)).forwarded())
                .isTrue();
        for (long scope : new long[] {1, 2, 3}) {
            assertThat(send(in, MmsTestPdus.deleteNamedVariableList(72, scope)).forwarded())
                    .as("scope %d", scope)
                    .isTrue();
        }
    }

    // ---------------------------------------------------------------- invokeID canonical form

    @Test
    void invokeIdsInCanonicalFormAreForwardedUnchanged() throws IOException {
        MmsRequestInspector in = inspector(rules("ALLOW", null));
        for (long id : new long[] {0, 0x7F, 0x80, 0xFF, 0x8000_0000L, 0xFFFF_FFFFL}) {
            byte[] pdu = MmsTestPdus.read(id, "XCBR1$ST$Pos");
            assertThat(send(in, pdu).up).as("invokeID %d", id).containsExactly(pdu);
        }
    }

    // ---------------------------------------------------------------- Helpers

    private final List<Object> evaluated = new ArrayList<>();

    private MmsRequestInspector inspector(RulesConfig rules) {
        ProxyConfig config = new ProxyConfig();
        config.setProtocol("iec61850");
        config.setRules(rules);
        RequestPipeline pipeline =
                new RequestPipeline(
                        new RuleEngine(config), List.of((req, result) -> evaluated.add(req)));
        return (MmsRequestInspector)
                new MmsRequestInspector(pipeline, rules).forSession("10.1.2.3");
    }

    private static RulesConfig rules(
            String defaultRead,
            Iec61850ServicesConfig services,
            Iec61850PointRuleConfig... objects) {
        return rules(defaultRead, "DENY", services, objects);
    }

    private static RulesConfig rules(
            String defaultRead,
            String defaultWrite,
            Iec61850ServicesConfig services,
            Iec61850PointRuleConfig... objects) {
        DirectionalActionConfig action = new DirectionalActionConfig();
        action.setRead(defaultRead);
        action.setWrite(defaultWrite);
        RulesConfig rules = new RulesConfig();
        rules.setDefaultAction(action);
        rules.setObjects(List.of(objects));
        if (services != null) {
            rules.setIec61850Services(services);
        }
        return rules;
    }

    private static Iec61850ServicesConfig services(
            boolean reports, boolean datasets, boolean files) {
        Iec61850ServicesConfig s = new Iec61850ServicesConfig();
        s.setAllowReports(reports);
        s.setAllowDynamicDatasets(datasets);
        s.setAllowFiles(files);
        return s;
    }

    private static Iec61850PointRuleConfig object(String reference, boolean allowWrite) {
        return object(reference, allowWrite, false);
    }

    private static Iec61850PointRuleConfig object(
            String reference, boolean allowWrite, boolean allowRead) {
        Iec61850PointRuleConfig c = new Iec61850PointRuleConfig();
        c.setReference(reference);
        c.setAllowWrite(allowWrite);
        c.setAllowRead(allowRead);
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

    /** Feeds one PDU through the inspector. */
    private static Io down(MmsRequestInspector in, byte[] pdu) throws IOException {
        return send(in, pdu);
    }

    private static Io send(MmsRequestInspector in, byte[] pdu) throws IOException {
        Io io = new Io();
        in.onDownstreamPdu(pdu, io.up::add, io.down::add);
        return io;
    }

    private static List<Long> failureCodes(Io io) {
        return codes(io);
    }

    private static List<Long> codes(Io io) {
        var service = io.response().getConfirmedResponsePDU().getService();
        List<Long> out = new ArrayList<>();
        if (service.getRead() != null) {
            service.getRead()
                    .getListOfAccessResult()
                    .getAccessResult()
                    .forEach(r -> out.add(r.getFailure().longValue()));
        } else {
            service.getWrite().getCHOICE().forEach(c -> out.add(c.getFailure().longValue()));
        }
        return out;
    }

    private static long accessErrorCode(Io io) {
        return io.response()
                .getConfirmedErrorPDU()
                .getServiceError()
                .getErrorClass()
                .getAccess()
                .longValue();
    }
}
