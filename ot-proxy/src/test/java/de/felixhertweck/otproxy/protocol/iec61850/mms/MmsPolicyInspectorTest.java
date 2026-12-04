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
    void selectIsRecognisedInAnyCaseAndDepth() throws IOException {
        MmsRequestInspector denied = inspector(rules("ALLOW", null, object(XCBR, false)));
        MmsRequestInspector allowed = inspector(rules("ALLOW", null, object(XCBR, true)));
        for (String item :
                new String[] {
                    "XCBR1$CO$Pos$sbo",
                    "XCBR1$co$Pos$SBO",
                    "XCBR1$Co$Pos$Sbo",
                    "XCBR1$CO$Pos$SBO$ctlVal"
                }) {
            Io d = down(denied, MmsTestPdus.read(5, item));
            assertThat(d.forwarded()).as(item).isFalse();
            assertThat(failureCodes(d)).as(item).containsExactly(3L);
            assertThat(down(allowed, MmsTestPdus.read(5, item)).forwarded()).as(item).isTrue();
        }
    }

    @Test
    void caseMismatchedRuleKeyIsNeverForwardedUnchecked() throws IOException {
        // Data object name in another case: not the configured key, so default deny applies.
        MmsRequestInspector in = inspector(rules("ALLOW", null, object(XCBR, true)));
        assertThat(down(in, MmsTestPdus.read(5, "XCBR1$CO$pos$SBO")).forwarded()).isFalse();
        assertThat(down(in, MmsTestPdus.read(5, "xcbr1$CO$Pos$SBO")).forwarded()).isFalse();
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
        Io cf = down(in, MmsTestPdus.read(1, "XCBR1$CF$Pos$ctlModel"));
        assertThat(cf.forwarded()).isFalse();
        assertThat(failureCodes(cf)).containsExactly(10L);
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
        Io request = down(in, MmsTestPdus.getNameList(11, 0, LD, null));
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
        assertThat(down(in, MmsTestPdus.getNameList(21, 0, LD, null)).forwarded()).isTrue();

        // Same invokeID while the GetNameList is outstanding: refused, never reaches the IED.
        Io reuse = down(in, MmsTestPdus.read(21, "XCBR1$ST$Pos"));
        assertThat(reuse.forwarded()).isFalse();
        assertThat(reuse.response().getConfirmedErrorPDU()).isNotNull();

        // The IED's GetNameList answer is therefore still filtered.
        List<byte[]> toClient = new ArrayList<>();
        in.onUpstreamPdu(MmsCodec.nameListResponse(21, LD_NAMES, false), toClient::add, b -> {});
        assertThat(MmsCodec.decodeNameListResponse(toClient.get(0)).orElseThrow().names())
                .doesNotContain("MMXU1", "MMXU1$MX", "MMXU1$MX$TotW");

        // Once answered, the invokeID is free again.
        assertThat(down(in, MmsTestPdus.read(21, "XCBR1$ST$Pos")).forwarded()).isTrue();
    }

    @Test
    void nameListWithNothingHiddenIsForwardedByteIdentical() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        down(in, MmsTestPdus.getNameList(12, 0, LD, null));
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
        down(in, MmsTestPdus.getNameList(13, 2, LD, null));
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
        down(in, MmsTestPdus.getNameList(14, 0, LD, null));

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
        down(in, MmsTestPdus.getNameList(19, 0, LD, null));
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
        down(in, MmsTestPdus.getNameList(20, 0, LD, null));
        byte[] error = MmsCodec.serviceErrorDenied(20, "x");
        byte[] report = {(byte) 0xA3, 0x00};
        byte[] unknownInvoke = MmsCodec.nameListResponse(99, List.of("MMXU1"), false);
        List<byte[]> toClient = new ArrayList<>();
        in.onUpstreamPdu(error, toClient::add, b -> {});
        in.onUpstreamPdu(report, toClient::add, b -> {});
        in.onUpstreamPdu(unknownInvoke, toClient::add, b -> {});
        assertThat(toClient).containsExactly(error, report, unknownInvoke);
        // pending(20) is gone: a later response with that id is not touched
        byte[] late = MmsCodec.nameListResponse(20, List.of("MMXU1"), false);
        toClient.clear();
        in.onUpstreamPdu(late, toClient::add, b -> {});
        assertThat(toClient).containsExactly(late);
    }

    // ---------------------------------------------------------------- Data sets

    @Test
    void dataSetWithHiddenMemberIsReplacedByError() throws IOException {
        MmsRequestInspector in = inspector(rules("DENY", null, object(XCBR, false, true)));
        assertThat(
                        down(in, MmsTestPdus.getNamedVariableListAttributes(21, LD, "LLN0$DS1"))
                                .forwarded())
                .isTrue();
        byte[] visible = MmsTestPdus.dataSetAttributesResponse(21, "LLN0$ST$Mod", "XCBR1$ST$Pos");
        List<byte[]> toClient = new ArrayList<>();
        in.onUpstreamPdu(visible, toClient::add, b -> {});
        assertThat(toClient).containsExactly(visible);

        down(in, MmsTestPdus.getNamedVariableListAttributes(22, LD, "LLN0$DS2"));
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
        DirectionalActionConfig action = new DirectionalActionConfig();
        action.setRead(defaultRead);
        action.setWrite("DENY");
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

    private static Io down(MmsRequestInspector in, byte[] pdu) throws IOException {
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
