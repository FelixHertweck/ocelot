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

/** Case-insensitivity, multi-item rate limiting, Identify/Status, read and service policy. */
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

    // ---------------------------------------------------------------- R1: case-insensitivity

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
    void unsetDefaultActionFailsSafeToHiding() {
        RulesConfig rules = new RulesConfig();
        MmsReadPolicy policy = MmsReadPolicy.from(rules);
        assertThat(policy.isLnHidden(LD, "MMXU1")).isTrue();
        assertThat(policy.isLnHidden(LD, "LLN0")).isFalse();
    }

    @Test
    void readableFcsRestrictReadsButNotControl() throws IOException {
        MmsRequestInspector in =
                inspector(
                        rules(
                                "ALLOW",
                                services(false, false, false, "ST", "mx"),
                                object(XCBR, true)));
        assertThat(down(in, MmsTestPdus.read(1, "XCBR1$ST$Pos$stVal")).forwarded()).isTrue();
        assertThat(down(in, MmsTestPdus.read(1, "MMXU1$MX$TotW")).forwarded()).isTrue();
        Io cf = down(in, MmsTestPdus.read(1, "XCBR1$CF$Pos$sboTimeout"));
        assertThat(cf.forwarded()).isFalse();
        assertThat(failureCodes(cf)).containsExactly(10L);
        // ctlModel of a write-allowed object is needed to operate it (see writeOnlyControlObject*)
        assertThat(down(in, MmsTestPdus.read(1, "XCBR1$CF$Pos$ctlModel")).forwarded()).isTrue();
        // FC CO remains governed by the control rules
        assertThat(down(in, MmsTestPdus.read(1, XCBR1_SBO())).forwarded()).isTrue();
    }

    private static String XCBR1_SBO() {
        return "XCBR1$CO$Pos$SBO";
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
    void getVariableAccessAttributesOnHiddenOrUnreadableIsNonExistent() throws IOException {
        MmsRequestInspector in =
                inspector(
                        rules(
                                "DENY",
                                services(false, false, false, "ST"),
                                object(XCBR, false, true)));
        assertThat(down(in, MmsTestPdus.getVariableAccessAttributes(1, LD, "XCBR1$ST")).forwarded())
                .isTrue();
        for (String item : new String[] {"MMXU1$MX", "XCBR1$CF", "mmxu1"}) {
            Io io = down(in, MmsTestPdus.getVariableAccessAttributes(1, LD, item));
            assertThat(io.forwarded()).as(item).isFalse();
            assertThat(accessErrorCode(io)).as(item).isEqualTo(2);
        }
    }

    // ---------------------------------------------------------------- GetNameList filtering

    private static final List<String> LD_NAMES =
            List.of(
                    "LLN0",
                    "LLN0$ST",
                    "LLN0$ST$Mod",
                    "XCBR1",
                    "XCBR1$ST",
                    "XCBR1$ST$Pos",
                    "MMXU1",
                    "MMXU1$MX",
                    "MMXU1$MX$TotW");

    @Test
    void nameListResponsesDropHiddenLogicalNodes() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        Io request = send(in, MmsTestPdus.getNameList(11, 0, LD, null));
        assertThat(request.forwarded()).isTrue();

        List<byte[]> toClient = new ArrayList<>();
        in.onUpstreamPdu(MmsCodec.nameListResponse(11, LD_NAMES, true), toClient::add, b -> {});
        assertThat(toClient).hasSize(1);
        var response = MmsCodec.decodeNameListResponse(toClient.get(0)).orElseThrow();
        assertThat(response.invokeId()).isEqualTo(11);
        assertThat(response.moreFollows()).isTrue();
        assertThat(response.names())
                .containsExactly(
                        "LLN0", "LLN0$ST", "LLN0$ST$Mod", "XCBR1", "XCBR1$ST", "XCBR1$ST$Pos");
    }

    @Test
    void reusingAnOutstandingInvokeIdCannotBypassNameListFiltering() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        assertThat(send(in, MmsTestPdus.getNameList(21, 0, LD, null)).forwarded()).isTrue();

        // Same invokeID while the GetNameList is outstanding: refused, never reaches the IED.
        Io reuse = send(in, MmsTestPdus.read(21, "XCBR1$ST$Pos"));
        assertThat(reuse.forwarded()).isFalse();
        assertThat(reuse.response().getConfirmedErrorPDU()).isNotNull();

        // The IED's GetNameList answer is therefore still filtered.
        List<byte[]> toClient = new ArrayList<>();
        in.onUpstreamPdu(MmsCodec.nameListResponse(21, LD_NAMES, false), toClient::add, b -> {});
        assertThat(MmsCodec.decodeNameListResponse(toClient.get(0)).orElseThrow().names())
                .doesNotContain("MMXU1", "MMXU1$MX", "MMXU1$MX$TotW");

        // Once answered, the invokeID is free again.
        assertThat(send(in, MmsTestPdus.read(21, "XCBR1$ST$Pos")).forwarded()).isTrue();
    }

    @Test
    void nameListWithNothingHiddenIsForwardedByteIdentical() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        send(in, MmsTestPdus.getNameList(12, 0, LD, null));
        byte[] response = MmsCodec.nameListResponse(12, List.of("LLN0", "XCBR1"), false);
        List<byte[]> toClient = new ArrayList<>();
        in.onUpstreamPdu(response, toClient::add, b -> {});
        assertThat(toClient).hasSize(1);
        assertThat(toClient.get(0)).isSameAs(response);
    }

    @Test
    void dataSetNameListsAreFilteredByLogicalNodeOnly() throws IOException {
        MmsRequestInspector in =
                inspector(
                        rules(
                                "DENY",
                                services(false, false, false, "ST"),
                                object(XCBR, false, true)));
        send(in, MmsTestPdus.getNameList(13, 2, LD, null));
        List<byte[]> toClient = new ArrayList<>();
        in.onUpstreamPdu(
                MmsCodec.nameListResponse(13, List.of("LLN0$DS1", "XCBR1$DS2", "MMXU1$DS3"), false),
                toClient::add,
                b -> {});
        assertThat(MmsCodec.decodeNameListResponse(toClient.get(0)).orElseThrow().names())
                .containsExactly("LLN0$DS1", "XCBR1$DS2");
    }

    @Test
    void emptyFilteredPageWithMoreFollowsContinuesUpstream() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        send(in, MmsTestPdus.getNameList(14, 0, LD, null));

        List<byte[]> toClient = new ArrayList<>();
        List<byte[]> toIed = new ArrayList<>();
        in.onUpstreamPdu(
                MmsCodec.nameListResponse(14, List.of("MMXU1", "MMXU1$MX"), true),
                toClient::add,
                toIed::add);
        // Nothing for the client yet (an empty page would leave it without continueAfter);
        // the proxy asks the IED for the next page itself, behind the last name it returned.
        assertThat(toClient).isEmpty();
        assertThat(toIed).hasSize(1);
        var next = (MmsCodec.ConfirmedRequest) MmsCodec.decode(toIed.get(0));
        assertThat(next.invokeId()).isEqualTo(14);
        assertThat(next.nameList().domainId()).isEqualTo(LD);
        assertThat(
                        MmsTestPdus.decode(toIed.get(0))
                                .getConfirmedRequestPDU()
                                .getService()
                                .getGetNameList()
                                .getContinueAfter()
                                .toString())
                .isEqualTo("MMXU1$MX");

        in.onUpstreamPdu(
                MmsCodec.nameListResponse(14, List.of("XCBR1", "MMXU2"), false),
                toClient::add,
                toIed::add);
        assertThat(MmsCodec.decodeNameListResponse(toClient.get(0)).orElseThrow().names())
                .containsExactly("XCBR1");
        assertThat(toIed).hasSize(1);
    }

    @Test
    void logicalDeviceListIsNotFilteredAndOtherNameListFormsAreDenied() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null));
        Io domains = down(in, MmsTestPdus.getNameList(15, 9, null, null));
        assertThat(domains.forwarded()).isTrue();
        // vmd-scoped variable list: cannot be mapped to logical nodes
        assertThat(down(in, MmsTestPdus.getNameList(16, 0, null, null)).forwarded()).isFalse();
        // journals
        assertThat(down(in, MmsTestPdus.getNameList(17, 8, LD, null)).forwarded()).isFalse();
    }

    @Test
    void nameListIsUnfilteredWhenNothingIsConfiguredToHide() throws IOException {
        MmsRequestInspector in = inspector(rules("ALLOW", null));
        assertThat(down(in, MmsTestPdus.getNameList(18, 8, LD, null)).forwarded()).isTrue();
    }

    @Test
    void undecodableNameListResponseIsReplacedByError() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null));
        send(in, MmsTestPdus.getNameList(19, 0, LD, null));
        // A Confirmed-Response for invokeID 19 that is not a GetNameList response
        byte[] other = MmsTestPdus.dataSetAttributesResponse(19, "LLN0$ST$Mod");
        List<byte[]> toClient = new ArrayList<>();
        in.onUpstreamPdu(other, toClient::add, b -> {});
        assertThat(toClient).hasSize(1);
        assertThat(MmsTestPdus.decode(toClient.get(0)).getConfirmedErrorPDU()).isNotNull();
    }

    @Test
    void errorResponsesAndUnrelatedPdusAreForwardedAndPendingIsCleared() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null));
        send(in, MmsTestPdus.getNameList(20, 0, LD, null));
        byte[] error = MmsCodec.serviceErrorDenied(20, "x");
        byte[] report = {(byte) 0xA3, 0x00};
        byte[] unknownInvoke = MmsCodec.nameListResponse(99, List.of("MMXU1"), false);
        List<byte[]> toClient = new ArrayList<>();
        in.onUpstreamPdu(error, toClient::add, b -> {});
        in.onUpstreamPdu(report, toClient::add, b -> {});
        in.onUpstreamPdu(unknownInvoke, toClient::add, b -> {});
        // a response without an outstanding request is dropped (it could not be filtered)
        assertThat(toClient).containsExactly(error, report);
        // pending(20) is gone: a later response with that id is dropped as well
        byte[] late = MmsCodec.nameListResponse(20, List.of("MMXU1"), false);
        assertThat(up(in, late)).isEmpty();
    }

    // ---------------------------------------------------------------- Data sets

    @Test
    void dataSetWithHiddenMemberIsReplacedByError() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        assertThat(
                        send(in, MmsTestPdus.getNamedVariableListAttributes(21, LD, "LLN0$DS1"))
                                .forwarded())
                .isTrue();
        byte[] visible = MmsTestPdus.dataSetAttributesResponse(21, "LLN0$ST$Mod", "XCBR1$ST$Pos");
        List<byte[]> toClient = new ArrayList<>();
        in.onUpstreamPdu(visible, toClient::add, b -> {});
        assertThat(toClient).containsExactly(visible);

        send(in, MmsTestPdus.getNamedVariableListAttributes(22, LD, "LLN0$DS2"));
        toClient.clear();
        in.onUpstreamPdu(
                MmsTestPdus.dataSetAttributesResponse(22, "XCBR1$ST$Pos", "MMXU1$MX$TotW"),
                toClient::add,
                b -> {});
        assertThat(toClient).hasSize(1);
        var error = MmsTestPdus.decode(toClient.get(0)).getConfirmedErrorPDU();
        assertThat(error.getInvokeID().longValue()).isEqualTo(22);
        assertThat(error.getServiceError().getErrorClass().getAccess().longValue()).isEqualTo(2);
    }

    @Test
    void dataSetRequestsInHiddenLogicalNodesAreNonExistent() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null));
        Io io = down(in, MmsTestPdus.getNamedVariableListAttributes(23, LD, "MMXU1$DS1"));
        assertThat(io.forwarded()).isFalse();
        assertThat(accessErrorCode(io)).isEqualTo(2);
    }

    // ---------------------------------------------------------------- Services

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
    void definingADataSetWithHiddenMembersIsDenied() throws IOException {
        // defineNamedVariableList() uses MMXU1$MX$TotW as its member
        MmsRequestInspector in =
                inspector(rules("DENY", services(false, true, false), object(XCBR, false, true)));
        assertThat(down(in, MmsTestPdus.defineNamedVariableList(31)).forwarded()).isFalse();
        MmsRequestInspector readable =
                inspector(
                        rules(
                                "DENY",
                                services(false, true, false),
                                object(LD + "/MMXU1.TotW", false, true)));
        assertThat(down(readable, MmsTestPdus.defineNamedVariableList(31)).forwarded()).isTrue();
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
    void reportControlWritesAreAllowedWhenEnabledButNotInHiddenLogicalNodes() throws IOException {
        MmsRequestInspector in =
                inspector(rules("DENY", services(true, false, false), object(XCBR, false, true)));
        assertThat(
                        down(
                                        in,
                                        MmsTestPdus.write(
                                                42,
                                                "LLN0$BR$brcb01$RptEna",
                                                MmsTestPdus.bool(true)))
                                .forwarded())
                .isTrue();
        assertThat(
                        down(
                                        in,
                                        MmsTestPdus.write(
                                                42,
                                                "XCBR1$RP$urcb01$RptEna",
                                                MmsTestPdus.bool(true)))
                                .forwarded())
                .isTrue();
        Io hidden =
                down(in, MmsTestPdus.write(43, "MMXU1$RP$urcb01$RptEna", MmsTestPdus.bool(true)));
        assertThat(hidden.forwarded()).isFalse();
        assertThat(failureCodes(hidden)).containsExactly(10L);
        // other FCs stay denied even with allow_reports
        assertThat(
                        down(in, MmsTestPdus.write(44, "LLN0$SP$x$y", MmsTestPdus.bool(true)))
                                .forwarded())
                .isFalse();
    }

    @Test
    void upstreamUnconfirmedPdusPassUnchanged() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null));
        byte[] report = {(byte) 0xA3, 0x03, (byte) 0x80, 0x01, 0x00};
        List<byte[]> toClient = new ArrayList<>();
        in.onUpstreamPdu(report, toClient::add, b -> {});
        assertThat(toClient).containsExactly(report);
    }

    // ---------------------------------------------------------------- Review fixes: correlation

    @Test
    void untrackedRequestTypesCannotLendTheirInvokeIdToANameList() throws IOException {
        // Read 7 outstanding, then GetNameList 7: formerly the Read response consumed the name
        // list entry and the IED's name list reached the client unfiltered.
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        assertThat(send(in, MmsTestPdus.read(7, "XCBR1$ST$Pos")).forwarded()).isTrue();
        Io reuse = send(in, MmsTestPdus.getNameList(7, 0, LD, null));
        assertThat(reuse.forwarded()).isFalse();
        assertThat(reuse.response().getConfirmedErrorPDU()).isNotNull();
        byte[] readResponse = MmsTestPdus.readResponse(7);
        assertThat(up(in, readResponse)).containsExactly(readResponse);
        // a stray second response for 7 (e.g. a name list) has no outstanding request: dropped
        assertThat(up(in, MmsCodec.nameListResponse(7, LD_NAMES, false))).isEmpty();
    }

    @Test
    void responseWithAnotherServiceThanTheRequestIsReplacedByAnError() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        // filtered entry (GetNameList) answered with a Read response
        send(in, MmsTestPdus.getNameList(8, 0, LD, null));
        List<byte[]> toClient = up(in, MmsTestPdus.readResponse(8));
        assertThat(toClient).hasSize(1);
        assertThat(
                        MmsTestPdus.decode(toClient.get(0))
                                .getConfirmedErrorPDU()
                                .getInvokeID()
                                .longValue())
                .isEqualTo(8);
        // the entry is consumed: the real name list arriving later is dropped, never unfiltered
        assertThat(up(in, MmsCodec.nameListResponse(8, LD_NAMES, false))).isEmpty();

        // unfiltered entry (Read) answered with a GetNameList response: not forwarded either
        send(in, MmsTestPdus.read(9, "XCBR1$ST$Pos"));
        toClient = up(in, MmsCodec.nameListResponse(9, LD_NAMES, false));
        assertThat(toClient).hasSize(1);
        assertThat(MmsTestPdus.decode(toClient.get(0)).getConfirmedErrorPDU()).isNotNull();
        // the invokeID is free again
        assertThat(send(in, MmsTestPdus.read(9, "XCBR1$ST$Pos")).forwarded()).isTrue();
    }

    @Test
    void outstandingRequestsAreCappedForAllServices() throws IOException {
        MmsRequestInspector in = inspector(rules("ALLOW", null));
        for (int i = 0; i < MmsRequestInspector.MAX_PENDING; i++) {
            assertThat(send(in, MmsTestPdus.read(i, "MMXU1$MX$TotW")).forwarded()).isTrue();
        }
        Io over = send(in, MmsTestPdus.read(100_000, "MMXU1$MX$TotW"));
        assertThat(over.forwarded()).isFalse();
        assertThat(accessErrorCode(over)).isEqualTo(3);
        // one response frees one slot
        up(in, MmsTestPdus.readResponse(0));
        assertThat(send(in, MmsTestPdus.read(100_000, "MMXU1$MX$TotW")).forwarded()).isTrue();
    }

    @Test
    void rejectFromTheIedFreesTheInvokeIdAndIsForwarded() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        send(in, MmsTestPdus.getNameList(12, 0, LD, null));
        byte[] reject = MmsTestPdus.reject(12);
        assertThat(up(in, reject)).containsExactly(reject);
        assertThat(send(in, MmsTestPdus.read(12, "XCBR1$ST$Pos")).forwarded()).isTrue();
    }

    // ---------------------------------------------------------------- invokeID canonical form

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
    void invokeIdsWithTheHighBitSetAreCorrelatedInTheirCanonicalForm() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        for (long id : new long[] {0x80, 0xFF, 0x8000_0000L, 0xFFFF_FFFFL}) {
            assertThat(send(in, MmsTestPdus.getNameList(id, 0, LD, null)).forwarded()).isTrue();
            List<byte[]> toClient = up(in, MmsCodec.nameListResponse(id, LD_NAMES, false));
            var response = MmsCodec.decodeNameListResponse(toClient.get(0)).orElseThrow();
            assertThat(response.invokeId()).isEqualTo(id);
            assertThat(response.names()).doesNotContain("MMXU1");
        }
        // a response echoing 255 non-canonically ("02 01 FF" = -1) matches nothing: dropped
        send(in, MmsTestPdus.getNameList(0xFF, 0, LD, null));
        assertThat(up(in, MmsCodec.nameListResponse(-1, LD_NAMES, false))).isEmpty();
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

    @Test
    void absentMoreFollowsMeansMoreFollow() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        byte[] absent = MmsTestPdus.nameListResponse(30, null, "LLN0", "XCBR1", "MMXU1");
        assertThat(MmsCodec.decodeNameListResponse(absent).orElseThrow().moreFollows()).isTrue();
        send(in, MmsTestPdus.getNameList(30, 0, LD, null));
        var filtered = MmsCodec.decodeNameListResponse(up(in, absent).get(0)).orElseThrow();
        assertThat(filtered.names()).containsExactly("LLN0", "XCBR1");
        assertThat(filtered.moreFollows()).isTrue();
        // explicitly encoded in the rewritten page
        assertThat(
                        MmsTestPdus.decode(MmsCodec.nameListResponse(30, filtered.names(), true))
                                .getConfirmedResponsePDU()
                                .getService()
                                .getGetNameList()
                                .getMoreFollows())
                .isNotNull();
    }

    @Test
    void moreFollowsTrueEncodedAsFfIsAccepted() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        byte[] ff =
                MmsTestPdus.withBooleanTrueAs(
                        MmsTestPdus.nameListResponse(31, true, "LLN0", "MMXU1"), 0x81, 0xFF);
        var decoded = MmsCodec.decodeNameListResponse(ff).orElseThrow();
        assertThat(decoded.moreFollows()).isTrue();
        send(in, MmsTestPdus.getNameList(31, 0, LD, null));
        var filtered = MmsCodec.decodeNameListResponse(up(in, ff).get(0)).orElseThrow();
        assertThat(filtered.names()).containsExactly("LLN0");
        assertThat(filtered.moreFollows()).isTrue();
        // nothing hidden: forwarded byte-identical, FF included
        send(in, MmsTestPdus.getNameList(32, 0, LD, null));
        byte[] visible =
                MmsTestPdus.withBooleanTrueAs(
                        MmsTestPdus.nameListResponse(32, true, "LLN0", "XCBR1"), 0x81, 0xFF);
        assertThat(up(in, visible)).containsExactly(visible);
    }

    @Test
    void nameListNamesOutsideTheIdentifierSetAreHidden() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        send(in, MmsTestPdus.getNameList(33, 0, LD, null));
        var filtered =
                MmsCodec.decodeNameListResponse(
                                up(
                                                in,
                                                MmsTestPdus.nameListResponse(
                                                        33, false, "LLN0", "LLN0\0X", "XCBR1"))
                                        .get(0))
                        .orElseThrow();
        assertThat(filtered.names()).containsExactly("LLN0", "XCBR1");
        // and a continueAfter with NUL never reaches the IED
        Io io = send(in, MmsTestPdus.getNameList(34, 0, LD, "XCBR1\0"));
        assertThat(io.forwarded()).isFalse();
    }

    // ---------------------------------------------------------------- Select of write-only objects

    @Test
    void writeOnlyObjectCanBeSelectedWhileItsLogicalNodeStaysHidden() throws IOException {
        // allow_write without allow_read under read DENY: XCBR1 is hidden, but Select is control
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, true, false)));
        assertThat(down(in, MmsTestPdus.read(40, "XCBR1$CO$Pos$SBO")).forwarded()).isTrue();
        for (String item : new String[] {"XCBR1$CO$Pos$Oper", "XCBR1$CO$Pos", "XCBR1$ST$Pos"}) {
            Io io = down(in, MmsTestPdus.read(41, item));
            assertThat(io.forwarded()).as(item).isFalse();
            assertThat(failureCodes(io)).as(item).containsExactly(10L);
        }
        // a denied Select in a hidden LN does not reveal the LN either
        Io other = down(in, MmsTestPdus.read(42, "XCBR2$CO$Pos$SBO"));
        assertThat(other.forwarded()).isFalse();
        assertThat(failureCodes(other)).containsExactly(10L);
    }

    // ---------------------------------------------------------------- RCB data set

    @Test
    void rcbDataSetCannotBeChangedWhileReadsAreFiltered() throws IOException {
        MmsRequestInspector in =
                inspector(rules("DENY", services(true, false, false), object(XCBR, false, true)));
        // the whole RCB structure (contains DatSet) and a non-string DatSet: denied right away
        Io whole =
                down(
                        in,
                        MmsTestPdus.write(
                                50,
                                "LLN0$BR$brcb01",
                                MmsTestPdus.visibleString("RelayIEDPROT/LLN0$X")));
        assertThat(whole.forwarded()).isFalse();
        assertThat(failureCodes(whole)).containsExactly(3L);
        Io notAString =
                down(in, MmsTestPdus.write(50, "LLN0$BR$brcb01$DatSet", MmsTestPdus.bool(true)));
        assertThat(notAString.forwarded()).isFalse();
        assertThat(failureCodes(notAString)).containsExactly(3L);

        // a changed DatSet: the IED is asked for the current value; the write never reaches it
        for (String item : new String[] {"LLN0$BR$brcb01$DatSet", "LLN0$RP$urcb01$datset"}) {
            byte[] write =
                    MmsTestPdus.write(50, item, MmsTestPdus.visibleString("RelayIEDPROT/LLN0$X"));
            Io io = send(in, write);
            assertThat(io.down).as(item).isEmpty();
            assertThat(io.up).as(item).hasSize(1);
            var read = (MmsCodec.ConfirmedRequest) MmsCodec.decode(io.up.get(0));
            assertThat(read.service()).isEqualTo(MmsCodec.Service.READ);
            assertThat(read.invokeId()).isEqualTo(50);
            assertThat(read.variables()).containsExactly(new MmsCodec.Variable(LD, item, false));
            Io answer =
                    upstream(
                            in,
                            MmsTestPdus.readResponse(
                                    50, MmsTestPdus.visibleString("RelayIEDPROT/LLN0$Events")));
            assertThat(answer.up).as(item).isEmpty();
            assertThat(failureCodes(answer)).as(item).containsExactly(3L);
        }
        for (String item :
                new String[] {
                    "LLN0$BR$brcb01$RptEna",
                    "LLN0$BR$brcb01$TrgOps",
                    "LLN0$BR$brcb01$IntgPd",
                    "LLN0$BR$brcb01$GI"
                }) {
            Io io = down(in, MmsTestPdus.write(51, item, MmsTestPdus.bool(true)));
            assertThat(io.up).as(item).hasSize(1);
            assertThat(MmsCodec.decode(io.up.get(0)))
                    .isInstanceOfSatisfying(
                            MmsCodec.ConfirmedRequest.class,
                            r -> assertThat(r.service()).isEqualTo(MmsCodec.Service.WRITE));
        }
        // nothing filtered: DatSet may be written, no check
        MmsRequestInspector open = inspector(rules("ALLOW", services(true, false, false)));
        byte[] write =
                MmsTestPdus.write(52, "LLN0$BR$brcb01$DatSet", MmsTestPdus.visibleString("x"));
        Io direct = down(open, write);
        assertThat(direct.up).containsExactly(write);
    }

    @Test
    void unchangedRcbDataSetIsForwardedAfterTheIedConfirmedIt() throws IOException {
        MmsRequestInspector in =
                inspector(rules("DENY", services(true, false, false), object(XCBR, false, true)));
        String current = "RelayIEDPROT/LLN0$Events";
        // same octets, and the IEC form with '.' between LN and data set name
        for (String written : new String[] {current, "RelayIEDPROT/LLN0.Events"}) {
            byte[] write =
                    MmsTestPdus.write(
                            60, "LLN0$BR$brcb01$DatSet", MmsTestPdus.visibleString(written));
            assertThat(send(in, write).up).hasSize(1); // the proxy's Read
            Io answer =
                    upstream(in, MmsTestPdus.readResponse(60, MmsTestPdus.visibleString(current)));
            assertThat(answer.down).as(written).isEmpty();
            assertThat(answer.up).as(written).hasSize(1);
            assertThat(answer.up.get(0)).as(written).isSameAs(write); // forwarded unchanged
            // the IED's Write response reaches the client (entry now stands for the Write)
            byte[] writeResponse = MmsCodec.writeDenied(60, 1);
            assertThat(up(in, writeResponse)).containsExactly(writeResponse);
        }
    }

    @Test
    void rcbDataSetCheckFailsClosed() throws IOException {
        MmsRequestInspector in =
                inspector(rules("DENY", services(true, false, false), object(XCBR, false, true)));
        String current = "RelayIEDPROT/LLN0$Events";
        byte[][] answers = {
            // other case, other or missing LD prefix, trailing octet: count as a change
            MmsTestPdus.readResponse(61, MmsTestPdus.visibleString("relayiedprot/LLN0$Events")),
            MmsTestPdus.readResponse(61, MmsTestPdus.visibleString("OtherLD/LLN0$Events")),
            MmsTestPdus.readResponse(61, MmsTestPdus.visibleString("LLN0$Events")),
            MmsTestPdus.readResponse(61, MmsTestPdus.visibleString(current + "\0")),
            // failure, other type, too many results, IED error, other service, IED reject
            MmsTestPdus.readResponse(61, (com.beanit.iec61850bean.internal.mms.asn1.Data) null),
            MmsTestPdus.readResponse(61, MmsTestPdus.integer(1)),
            MmsTestPdus.readResponse(
                    61, MmsTestPdus.visibleString(current), MmsTestPdus.visibleString(current)),
            MmsCodec.serviceErrorDenied(61, "no"),
            MmsCodec.writeDenied(61, 1),
            MmsTestPdus.reject(61)
        };
        for (byte[] answer : answers) {
            byte[] write =
                    MmsTestPdus.write(
                            61, "LLN0$BR$brcb01$DatSet", MmsTestPdus.visibleString(current));
            assertThat(send(in, write).up).hasSize(1);
            Io io = upstream(in, answer);
            assertThat(io.up).isEmpty();
            // the client gets the same denial as for a changed DatSet, never the IED's PDU
            assertThat(failureCodes(io)).containsExactly(3L);
        }
        // and the invokeID is free again afterwards
        assertThat(down(in, MmsTestPdus.read(61, "XCBR1$ST$Pos")).forwarded()).isTrue();
    }

    @Test
    void multiItemRcbWriteChecksOnlyDatSetAndCountsTheRateLimitOnce() throws IOException {
        Iec61850PointRuleConfig xcbr = object(XCBR, true, true);
        xcbr.setWrite(limit(1));
        MmsRequestInspector in = inspector(rules("DENY", services(true, false, false), xcbr));
        String current = "RelayIEDPROT/LLN0$Events";
        com.beanit.iec61850bean.internal.mms.asn1.VariableDefs.SEQUENCE[] rcbItems = {
            MmsTestPdus.var("LLN0$RP$urcb01$RptID"),
            MmsTestPdus.var("LLN0$RP$urcb01$DatSet"),
            MmsTestPdus.var("LLN0$RP$urcb01$IntgPd"),
            MmsTestPdus.var("XCBR1$CO$Pos$Oper")
        };
        Data ctl = MmsTestPdus.control(MmsTestPdus.bool(true));

        // libiec61850 setRCBValues style: several RCB attributes plus (here) an Oper item
        byte[] changed =
                MmsTestPdus.write(
                        70,
                        rcbItems,
                        MmsTestPdus.visibleString("rpt"),
                        MmsTestPdus.visibleString("RelayIEDPROT/LLN0$Other"),
                        MmsTestPdus.unsigned(1000),
                        ctl);
        Io io = send(in, changed);
        var read = (MmsCodec.ConfirmedRequest) MmsCodec.decode(io.up.get(0));
        assertThat(read.variables())
                .containsExactly(new MmsCodec.Variable(LD, "LLN0$RP$urcb01$DatSet", false));
        Io denied = upstream(in, MmsTestPdus.readResponse(70, MmsTestPdus.visibleString(current)));
        assertThat(denied.up).isEmpty();
        assertThat(failureCodes(denied)).containsExactly(3L, 3L, 3L, 3L);

        // the denied write cost no rate-limit budget: an unchanged one passes and uses it once
        byte[] unchanged =
                MmsTestPdus.write(
                        71,
                        rcbItems,
                        MmsTestPdus.visibleString("rpt"),
                        MmsTestPdus.visibleString(current),
                        MmsTestPdus.unsigned(1000),
                        ctl);
        assertThat(send(in, unchanged).up).hasSize(1);
        Io allowed = upstream(in, MmsTestPdus.readResponse(71, MmsTestPdus.visibleString(current)));
        assertThat(allowed.up).containsExactly(unchanged);
        in.onUpstreamPdu(MmsCodec.writeDenied(71, 4), b -> {}, b -> {});

        // budget (1) used up by exactly that write
        Io limited = down(in, MmsTestPdus.write(72, "XCBR1$CO$Pos$Oper", ctl));
        assertThat(limited.forwarded()).isFalse();
    }

    @Test
    void datSetReferencesDifferOnlyInTheLnSeparator() {
        assertThat(MmsRequestInspector.sameDataSetReference("LD/LLN0$DS1", "LD/LLN0$DS1")).isTrue();
        assertThat(MmsRequestInspector.sameDataSetReference("LD/LLN0$DS1", "LD/LLN0.DS1")).isTrue();
        assertThat(MmsRequestInspector.sameDataSetReference("", "")).isTrue();
        for (String other :
                new String[] {
                    "LD/LLN0$ds1", "ld/LLN0$DS1", "LLN0$DS1", "LD.LLN0$DS1", "", "LD/LLN0$DS1 "
                }) {
            assertThat(MmsRequestInspector.sameDataSetReference("LD/LLN0$DS1", other))
                    .as(other)
                    .isFalse();
        }
    }

    // ---------------------------------------------------------------- continueAfter

    @Test
    void hiddenContinueAfterIsRefusedAlikeWhetherOrNotTheNameExists() throws IOException {
        MmsRequestInspector in =
                inspector(
                        rules(
                                "DENY",
                                services(false, false, false, "ST"),
                                object(XCBR, false, true)));
        // hidden LN (existing and made-up names), unreadable FC in a visible LN, unparsable
        byte[] reference = null;
        for (String after :
                new String[] {"MMXU1$MX$TotW", "MMXU1", "NOPE1$MX$X", "XCBR1$CF$Pos", "XCBR1$$X"}) {
            Io io = send(in, MmsTestPdus.getNameList(80, 0, LD, after));
            assertThat(io.forwarded()).as(after).isFalse();
            assertThat(accessErrorCode(io)).as(after).isEqualTo(2);
            if (reference == null) {
                reference = io.down.get(0);
            }
            assertThat(io.down.get(0)).as(after).isEqualTo(reference); // identical answer
        }
        // visible names (any case) are forwarded to the IED unchanged
        for (String after : new String[] {"XCBR1$ST$Pos", "xcbr1$st$pos", "LLN0", "XCBR1"}) {
            byte[] request = MmsTestPdus.getNameList(81, 0, LD, after);
            Io io = down(in, request);
            assertThat(io.up).as(after).containsExactly(request);
        }
        // data set names: Logical Node only
        assertThat(down(in, MmsTestPdus.getNameList(82, 2, LD, "XCBR1$DS2")).forwarded()).isTrue();
        Io hiddenDs = down(in, MmsTestPdus.getNameList(82, 2, LD, "MMXU1$DS3"));
        assertThat(hiddenDs.forwarded()).isFalse();
        assertThat(accessErrorCode(hiddenDs)).isEqualTo(2);

        // without filtering every continueAfter is the IED's business
        MmsRequestInspector open = inspector(rules("ALLOW", null));
        assertThat(down(open, MmsTestPdus.getNameList(83, 0, LD, "MMXU1$MX$TotW")).forwarded())
                .isTrue();
    }

    @Test
    void proxyContinuationCarriesTheIedsOctetsUnchanged() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        send(in, MmsTestPdus.getNameList(84, 0, LD, null));
        List<byte[]> toClient = new ArrayList<>();
        List<byte[]> toIed = new ArrayList<>();
        // last name has an octet outside the Identifier set (hidden): 0xE9
        in.onUpstreamPdu(
                MmsCodec.nameListResponse(84, List.of("MMXU1", "MMXU1\u00e9"), true),
                toClient::add,
                toIed::add);
        assertThat(toClient).isEmpty();
        assertThat(
                        MmsTestPdus.decode(toIed.get(0))
                                .getConfirmedRequestPDU()
                                .getService()
                                .getGetNameList()
                                .getContinueAfter()
                                .value)
                .containsExactly('M', 'M', 'X', 'U', '1', (byte) 0xE9);
    }

    // ---------------------------------------------------------------- write-only control objects

    @Test
    void writeOnlyControlObjectCanBeSetUpByLibiec61850() throws IOException {
        // allow_write without allow_read, LN hidden, FC CF not readable either
        MmsRequestInspector in =
                inspector(
                        rules(
                                "DENY",
                                services(false, true, false, "ST"),
                                object(XCBR, true, false)));
        // ControlObjectClient_create: Read LN$CF$DO$ctlModel, GetVariableAccessAttributes LN$CO$DO
        for (String item : new String[] {"XCBR1$CF$Pos$ctlModel", "xcbr1$cf$pos$CTLMODEL"}) {
            assertThat(down(in, MmsTestPdus.read(90, item)).forwarded()).as(item).isTrue();
        }
        for (String item :
                new String[] {
                    "XCBR1$CO$Pos", "xcbr1$co$POS", "XCBR1$CO$Pos$Oper", "XCBR1$CO$Pos$Oper$ctlVal"
                }) {
            assertThat(down(in, MmsTestPdus.getVariableAccessAttributes(91, LD, item)).forwarded())
                    .as(item)
                    .isTrue();
        }
        // everything else of the hidden LN stays hidden
        for (String item :
                new String[] {
                    "XCBR1$CF$Pos$sboTimeout",
                    "XCBR1$CF$Pos",
                    "XCBR1$CF$Pos$ctlModel$x",
                    "XCBR1$ST$Pos$stVal",
                    "XCBR1$CF$Other$ctlModel"
                }) {
            Io io = down(in, MmsTestPdus.read(92, item));
            assertThat(io.forwarded()).as(item).isFalse();
            assertThat(failureCodes(io)).as(item).containsExactly(10L);
        }
        for (String item : new String[] {"XCBR1", "XCBR1$CO", "XCBR1$CF$Pos", "XCBR1$ST$Pos"}) {
            Io io = down(in, MmsTestPdus.getVariableAccessAttributes(93, LD, item));
            assertThat(io.forwarded()).as(item).isFalse();
            assertThat(accessErrorCode(io)).as(item).isEqualTo(2);
        }
        // objects whose rule does not allow writing get the hidden-object answer
        Io other = down(in, MmsTestPdus.getVariableAccessAttributes(94, LD, "XCBR2$CO$Pos"));
        assertThat(other.forwarded()).isFalse();
        assertThat(accessErrorCode(other)).isEqualTo(2);
        Io otherCtlModel = down(in, MmsTestPdus.read(95, "XCBR2$CF$Pos$ctlModel"));
        assertThat(otherCtlModel.forwarded()).isFalse();
        assertThat(failureCodes(otherCtlModel)).containsExactly(10L);
        // set-up lookups are not control requests: no write violation is reported for them
        assertThat(evaluated).isEmpty();
        // ctlModel of a hidden LN cannot become a data set member (reported values)
        assertThat(
                        down(
                                        in,
                                        MmsTestPdus.defineNamedVariableList(
                                                96,
                                                MmsTestPdus.aaName("ds"),
                                                "XCBR1$CF$Pos$ctlModel"))
                                .forwarded())
                .isFalse();
    }

    // ---------------------------------------------------------------- Dynamic data sets

    @Test
    void dataSetMembersMustPassTheReadCheck() throws IOException {
        MmsRequestInspector in =
                inspector(
                        rules(
                                "DENY",
                                services(false, true, false, "ST", "MX"),
                                object(XCBR, true, true)));
        var name = MmsTestPdus.domainName(LD, "LLN0$New");
        assertThat(
                        down(in, MmsTestPdus.defineNamedVariableList(60, name, "XCBR1$ST$Pos"))
                                .forwarded())
                .isTrue();
        assertThat(
                        down(
                                        in,
                                        MmsTestPdus.defineNamedVariableList(
                                                60, MmsTestPdus.aaName("New"), "XCBR1$ST$Pos"))
                                .forwarded())
                .isTrue();
        for (String member :
                new String[] {
                    "XCBR1", // whole LN (structural, contains SBO)
                    "XCBR1$CO$Pos", // structural CO
                    "XCBR1$CO$Pos$SBO", // control objects are never members
                    "MMXU1$MX$TotW", // hidden LN
                    "XCBR1$CF$Pos$ctlModel", // FC not readable
                    "XCBR1$ST$Pos\0" // invalid identifier
                }) {
            Io io = down(in, MmsTestPdus.defineNamedVariableList(61, name, member));
            assertThat(io.forwarded()).as(member).isFalse();
        }
        // the data set itself must not be placed in a hidden LN, nor be VMD-specific
        assertThat(
                        down(
                                        in,
                                        MmsTestPdus.defineNamedVariableList(
                                                62,
                                                MmsTestPdus.domainName(LD, "MMXU1$New"),
                                                "XCBR1$ST$Pos"))
                                .forwarded())
                .isFalse();
        assertThat(
                        down(
                                        in,
                                        MmsTestPdus.defineNamedVariableList(
                                                62, MmsTestPdus.vmdName("New"), "XCBR1$ST$Pos"))
                                .forwarded())
                .isFalse();
        assertThat(evaluated).isEmpty(); // no Select was evaluated for the SBO member
    }

    @Test
    void deleteNamedVariableListChecksNamesAndDeniesNonSpecificScopes() throws IOException {
        MmsRequestInspector in =
                inspector(rules("DENY", services(false, true, false), object(XCBR, false, true)));
        var visible = MmsTestPdus.domainName(LD, "XCBR1$DS");
        var hidden = MmsTestPdus.domainName(LD, "MMXU1$DS");
        var own = MmsTestPdus.aaName("Mine");
        assertThat(down(in, MmsTestPdus.deleteNamedVariableList(70, 0L, visible)).forwarded())
                .isTrue();
        assertThat(
                        down(in, MmsTestPdus.deleteNamedVariableList(70, null, visible, own))
                                .forwarded())
                .isTrue();
        assertThat(
                        down(in, MmsTestPdus.deleteNamedVariableList(71, 0L, visible, hidden))
                                .forwarded())
                .isFalse();
        assertThat(
                        down(
                                        in,
                                        MmsTestPdus.deleteNamedVariableList(
                                                71, 0L, MmsTestPdus.vmdName("x")))
                                .forwarded())
                .isFalse();
        assertThat(down(in, MmsTestPdus.deleteNamedVariableList(71, 0L)).forwarded()).isFalse();
        // aa-specific (1), domain (2) and vmd (3): "delete all", denied
        for (long scope : new long[] {1, 2, 3}) {
            Io io = down(in, MmsTestPdus.deleteNamedVariableList(72, scope));
            assertThat(io.forwarded()).as("scope %d", scope).isFalse();
            assertThat(accessErrorCode(io)).isEqualTo(3);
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
            boolean reports, boolean datasets, boolean files, String... readableFcs) {
        Iec61850ServicesConfig s = new Iec61850ServicesConfig();
        s.setAllowReports(reports);
        s.setAllowDynamicDatasets(datasets);
        s.setAllowFiles(files);
        if (readableFcs.length > 0) {
            s.setReadableFcs(List.of(readableFcs));
        }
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

    /**
     * Feeds one PDU through the inspector; a forwarded request is completed by an IED error
     * response right away, so its invokeID is free again.
     */
    private static Io down(MmsRequestInspector in, byte[] pdu) throws IOException {
        Io io = send(in, pdu);
        if (io.forwarded()
                && MmsCodec.decode(io.up.get(0)) instanceof MmsCodec.ConfirmedRequest request) {
            in.onUpstreamPdu(
                    MmsCodec.serviceErrorDenied(request.invokeId(), "test"), b -> {}, b -> {});
        }
        return io;
    }

    /** Feeds one PDU through the inspector; a forwarded request stays outstanding. */
    private static Io send(MmsRequestInspector in, byte[] pdu) throws IOException {
        Io io = new Io();
        in.onDownstreamPdu(pdu, io.up::add, io.down::add);
        return io;
    }

    /**
     * Feeds one upstream PDU through the inspector: {@code up} towards the IED, {@code down} to the
     * client.
     */
    private static Io upstream(MmsRequestInspector in, byte[] pdu) throws IOException {
        Io io = new Io();
        in.onUpstreamPdu(pdu, io.down::add, io.up::add);
        return io;
    }

    /** What the client receives for one upstream PDU. */
    private static List<byte[]> up(MmsRequestInspector in, byte[] pdu) throws IOException {
        List<byte[]> toClient = new ArrayList<>();
        in.onUpstreamPdu(pdu, toClient::add, b -> {});
        return toClient;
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
