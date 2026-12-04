package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;

import com.beanit.asn1bean.ber.ReverseByteArrayOutputStream;
import com.beanit.asn1bean.ber.types.BerBitString;
import com.beanit.asn1bean.ber.types.BerInteger;
import com.beanit.asn1bean.ber.types.string.BerVisibleString;
import com.beanit.iec61850bean.internal.mms.asn1.AccessResult;
import com.beanit.iec61850bean.internal.mms.asn1.ConfirmedErrorPDU;
import com.beanit.iec61850bean.internal.mms.asn1.ConfirmedRequestPDU;
import com.beanit.iec61850bean.internal.mms.asn1.ConfirmedResponsePDU;
import com.beanit.iec61850bean.internal.mms.asn1.ConfirmedServiceRequest;
import com.beanit.iec61850bean.internal.mms.asn1.ConfirmedServiceResponse;
import com.beanit.iec61850bean.internal.mms.asn1.Data;
import com.beanit.iec61850bean.internal.mms.asn1.DataAccessError;
import com.beanit.iec61850bean.internal.mms.asn1.DefineNamedVariableListRequest;
import com.beanit.iec61850bean.internal.mms.asn1.GetNameListRequest;
import com.beanit.iec61850bean.internal.mms.asn1.GetNameListResponse;
import com.beanit.iec61850bean.internal.mms.asn1.GetNamedVariableListAttributesResponse;
import com.beanit.iec61850bean.internal.mms.asn1.Identifier;
import com.beanit.iec61850bean.internal.mms.asn1.MMSpdu;
import com.beanit.iec61850bean.internal.mms.asn1.ObjectName;
import com.beanit.iec61850bean.internal.mms.asn1.ReadRequest;
import com.beanit.iec61850bean.internal.mms.asn1.ReadResponse;
import com.beanit.iec61850bean.internal.mms.asn1.ServiceError;
import com.beanit.iec61850bean.internal.mms.asn1.Unsigned32;
import com.beanit.iec61850bean.internal.mms.asn1.VariableAccessSpecification;
import com.beanit.iec61850bean.internal.mms.asn1.VariableDefs;
import com.beanit.iec61850bean.internal.mms.asn1.WriteRequest;
import com.beanit.iec61850bean.internal.mms.asn1.WriteResponse;

/**
 * The only class that touches the {@code iec61850bean} {@code internal.mms.asn1} package. It
 * decodes a raw MMS PDU into a small, library-neutral model ({@link Pdu}) and encodes the few PDUs
 * the proxy generates itself (denial responses), so a library upgrade breaks in one place.
 *
 * <p>Decoding is strict (fail-closed): a PDU is only reported as decoded if re-encoding the decoded
 * object tree yields exactly the received bytes. Anything the generated codec silently ignores
 * (unknown fields, trailing bytes, indefinite lengths, non-minimal encodings) therefore ends up as
 * {@link Undecodable}, which the policy layer must treat as hostile.
 */
public final class MmsCodec {

    /** ISO 9506 DataAccessError {@code object-access-denied}. */
    public static final long DATA_ACCESS_ERROR_OBJECT_ACCESS_DENIED = 3;

    /** ISO 9506 ServiceError class {@code access}, value {@code object-access-denied}. */
    public static final long SERVICE_ERROR_ACCESS_OBJECT_ACCESS_DENIED = 3;

    /** ISO 9506 DataAccessError {@code object-non-existent}. */
    public static final long DATA_ACCESS_ERROR_OBJECT_NON_EXISTENT = 10;

    /**
     * ISO 9506 ServiceError class {@code access}, value {@code object-non-existent} (2; the same
     * numbering {@code iec61850bean}'s client maps to "instance not available").
     */
    public static final long SERVICE_ERROR_ACCESS_OBJECT_NON_EXISTENT = 2;

    /** GetNameList object classes (ISO 9506 basicObjectClass) the policy distinguishes. */
    public static final long OBJECT_CLASS_NAMED_VARIABLE = 0;

    public static final long OBJECT_CLASS_NAMED_VARIABLE_LIST = 2;
    public static final long OBJECT_CLASS_DOMAIN = 9;

    private static final int TAG_CONFIRMED_RESPONSE = 0xA1;
    private static final int TAG_CONFIRMED_ERROR = 0xA2;

    private MmsCodec() {}

    /** Confirmed services the generated codec knows about. */
    public enum Service {
        /** Identify and Status are not in the generated codec; recognised structurally. */
        IDENTIFY,
        STATUS,
        GET_NAME_LIST,
        READ,
        WRITE,
        GET_VARIABLE_ACCESS_ATTRIBUTES,
        DEFINE_NAMED_VARIABLE_LIST,
        GET_NAMED_VARIABLE_LIST_ATTRIBUTES,
        DELETE_NAMED_VARIABLE_LIST,
        FILE_OPEN,
        FILE_READ,
        FILE_CLOSE,
        FILE_DELETE,
        FILE_DIRECTORY,
        /** Decoded, but none of the known services was selected. */
        UNKNOWN
    }

    /**
     * One variable of a Read/Write request. {@code domainId} is {@code null} unless the name is
     * domain-specific; vmd-specific, aa-specific or missing names have {@code domainId == null}.
     */
    public record Variable(String domainId, String itemId, boolean alternateAccess) {}

    /** Result of {@link #decode(byte[])}. */
    public sealed interface Pdu permits ConfirmedRequest, ConcludeRequest, OtherPdu, Undecodable {}

    /**
     * A confirmed service request.
     *
     * @param variables the list-of-variable entries (Read/Write only, else empty)
     * @param variableListName a named variable list (data set) is addressed instead of variables
     * @param controlValues Write only: per data element the numeric value of the first member of a
     *     structure (ctlVal of Oper/SBOw/Cancel), empty where the element is not such a structure
     *     or its first member has no supported numeric type
     * @param dataCount Write only: number of data elements
     * @param name GetVariableAccessAttributes: the variable; GetNamedVariableListAttributes and
     *     DefineNamedVariableList: the data set; else {@code null}. Non domain-specific names have
     *     {@code domainId == null}.
     * @param nameList GetNameList only, else {@code null}
     */
    public record ConfirmedRequest(
            long invokeId,
            Service service,
            List<Variable> variables,
            boolean variableListName,
            int dataCount,
            List<OptionalDouble> controlValues,
            Variable name,
            NameListQuery nameList)
            implements Pdu {

        ConfirmedRequest(long invokeId, Service service) {
            this(invokeId, service, List.of(), false, 0, List.of(), null, null);
        }
    }

    /** Where a GetNameList looks. */
    public enum Scope {
        VMD,
        DOMAIN,
        AA,
        UNKNOWN
    }

    /**
     * Relevant parts of a GetNameList request.
     *
     * @param objectClass basicObjectClass, or -1 if the class is not a basic object class
     * @param domainId set iff {@code scope == DOMAIN}
     */
    public record NameListQuery(long objectClass, Scope scope, String domainId) {}

    /** Decoded GetNameList response. */
    public record NameListResponse(long invokeId, List<String> names, boolean moreFollows) {}

    /** Kind of an upstream PDU as far as the proxy needs to know without decoding it. */
    public enum UpstreamKind {
        CONFIRMED_RESPONSE,
        CONFIRMED_ERROR,
        OTHER
    }

    /** First-level look at an upstream PDU: kind and (for confirmed PDUs) the invokeID. */
    public record UpstreamHeader(UpstreamKind kind, OptionalLong invokeId) {}

    /** MMS Conclude-Request. */
    public record ConcludeRequest() implements Pdu {}

    /** A well-formed MMS PDU of any other kind (unconfirmed, reject, initiate, ...). */
    public record OtherPdu(String kind) implements Pdu {}

    /**
     * Bytes that did not decode (or did not round-trip).
     *
     * @param confirmedRequestInvokeId set if the bytes at least look like a Confirmed-Request, so
     *     that the policy layer can answer it
     */
    public record Undecodable(String reason, OptionalLong confirmedRequestInvokeId)
            implements Pdu {}

    // --- Decoding ---

    public static Pdu decode(byte[] bytes) {
        MMSpdu pdu = new MMSpdu();
        try {
            ByteArrayInputStream in = new ByteArrayInputStream(bytes);
            pdu.decode(in, null);
            if (in.available() != 0) {
                return undecodable("trailing bytes after MMS PDU", bytes);
            }
            if (!Arrays.equals(encodeToBytes(pdu), bytes)) {
                return undecodable("non-canonical or partially ignored encoding", bytes);
            }
        } catch (IOException | RuntimeException e) {
            return identifyOrStatus(bytes)
                    .orElseGet(() -> undecodable("decode error: " + e.getMessage(), bytes));
        }
        if (pdu.getConfirmedRequestPDU() != null) {
            return toConfirmedRequest(pdu.getConfirmedRequestPDU(), bytes);
        }
        if (pdu.getConcludeRequestPDU() != null) {
            return new ConcludeRequest();
        }
        return new OtherPdu(kindOf(pdu));
    }

    private static Pdu undecodable(String reason, byte[] bytes) {
        return new Undecodable(reason, looseInvokeId(bytes));
    }

    private static Pdu toConfirmedRequest(ConfirmedRequestPDU req, byte[] bytes) {
        if (req.getInvokeID() == null || req.getService() == null) {
            return undecodable("confirmed request without invokeID or service", bytes);
        }
        long invokeId = req.getInvokeID().longValue();
        ConfirmedServiceRequest svc = req.getService();
        if (svc.getRead() != null) {
            return readRequest(invokeId, svc.getRead());
        }
        if (svc.getWrite() != null) {
            return writeRequest(invokeId, svc.getWrite());
        }
        Service service = otherService(svc);
        Variable name = null;
        List<Variable> members = List.of();
        NameListQuery nameList = null;
        if (service == Service.GET_VARIABLE_ACCESS_ATTRIBUTES) {
            name = variable(svc.getGetVariableAccessAttributes().getName(), false);
        } else if (service == Service.GET_NAMED_VARIABLE_LIST_ATTRIBUTES) {
            name = variable(svc.getGetNamedVariableListAttributes(), false);
        } else if (service == Service.DEFINE_NAMED_VARIABLE_LIST) {
            DefineNamedVariableListRequest define = svc.getDefineNamedVariableList();
            name = variable(define.getVariableListName(), false);
            members = defs(define.getListOfVariable());
        } else if (service == Service.GET_NAME_LIST) {
            nameList = nameListQuery(svc.getGetNameList());
        }
        return new ConfirmedRequest(
                invokeId, service, members, false, 0, List.of(), name, nameList);
    }

    private static NameListQuery nameListQuery(GetNameListRequest req) {
        long objectClass =
                req.getObjectClass() != null && req.getObjectClass().getBasicObjectClass() != null
                        ? req.getObjectClass().getBasicObjectClass().longValue()
                        : -1;
        GetNameListRequest.ObjectScope scope = req.getObjectScope();
        if (scope == null) {
            return new NameListQuery(objectClass, Scope.UNKNOWN, null);
        }
        if (scope.getDomainSpecific() != null) {
            return new NameListQuery(
                    objectClass, Scope.DOMAIN, scope.getDomainSpecific().toString());
        }
        if (scope.getVmdSpecific() != null) {
            return new NameListQuery(objectClass, Scope.VMD, null);
        }
        if (scope.getAaSpecific() != null) {
            return new NameListQuery(objectClass, Scope.AA, null);
        }
        return new NameListQuery(objectClass, Scope.UNKNOWN, null);
    }

    private static Variable variable(ObjectName name, boolean alternateAccess) {
        if (name != null && name.getDomainSpecific() != null) {
            ObjectName.DomainSpecific ds = name.getDomainSpecific();
            return new Variable(
                    ds.getDomainID().toString(), ds.getItemID().toString(), alternateAccess);
        }
        return new Variable(null, null, alternateAccess);
    }

    private static List<Variable> defs(VariableDefs defs) {
        List<Variable> out = new ArrayList<>();
        if (defs == null) {
            return out;
        }
        for (VariableDefs.SEQUENCE def : defs.getSEQUENCE()) {
            ObjectName name =
                    def.getVariableSpecification() != null
                            ? def.getVariableSpecification().getName()
                            : null;
            out.add(variable(name, def.getAlternateAccess() != null));
        }
        return out;
    }

    /**
     * Identify ({@code A0 len 02 n invokeID 82 00}) and Status ({@code ... 80 01 b}) are not in the
     * generated codec. Recognised only for exactly this minimal shape; anything else stays
     * undecodable.
     */
    private static Optional<Pdu> identifyOrStatus(byte[] b) {
        try {
            if (b.length < 7 || (b[0] & 0xFF) != 0xA0 || (b[1] & 0x80) != 0) {
                return Optional.empty();
            }
            if (b[1] != b.length - 2 || (b[2] & 0xFF) != 0x02) {
                return Optional.empty();
            }
            int n = b[3] & 0xFF;
            if (n < 1 || n > 5 || (b[4] & 0x80) != 0) { // also rejects negative invokeIDs
                return Optional.empty();
            }
            int serviceAt = 4 + n;
            long invokeId = 0;
            for (int k = 0; k < n; k++) {
                invokeId = (invokeId << 8) | (b[4 + k] & 0xFF);
            }
            int remaining = b.length - serviceAt;
            if (remaining == 2 && (b[serviceAt] & 0xFF) == 0x82 && b[serviceAt + 1] == 0) {
                return Optional.of(new ConfirmedRequest(invokeId, Service.IDENTIFY));
            }
            if (remaining == 3 && (b[serviceAt] & 0xFF) == 0x80 && b[serviceAt + 1] == 1) {
                return Optional.of(new ConfirmedRequest(invokeId, Service.STATUS));
            }
            return Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private static Service otherService(ConfirmedServiceRequest svc) {
        if (svc.getGetNameList() != null) return Service.GET_NAME_LIST;
        if (svc.getGetVariableAccessAttributes() != null) {
            return Service.GET_VARIABLE_ACCESS_ATTRIBUTES;
        }
        if (svc.getDefineNamedVariableList() != null) return Service.DEFINE_NAMED_VARIABLE_LIST;
        if (svc.getGetNamedVariableListAttributes() != null) {
            return Service.GET_NAMED_VARIABLE_LIST_ATTRIBUTES;
        }
        if (svc.getDeleteNamedVariableList() != null) return Service.DELETE_NAMED_VARIABLE_LIST;
        if (svc.getFileOpen() != null) return Service.FILE_OPEN;
        if (svc.getFileRead() != null) return Service.FILE_READ;
        if (svc.getFileClose() != null) return Service.FILE_CLOSE;
        if (svc.getFileDelete() != null) return Service.FILE_DELETE;
        if (svc.getFileDirectory() != null) return Service.FILE_DIRECTORY;
        return Service.UNKNOWN;
    }

    private static Pdu readRequest(long invokeId, ReadRequest read) {
        VariableAccessSpecification spec = read.getVariableAccessSpecification();
        return new ConfirmedRequest(
                invokeId,
                Service.READ,
                variables(spec),
                spec != null && spec.getVariableListName() != null,
                0,
                List.of(),
                null,
                null);
    }

    private static Pdu writeRequest(long invokeId, WriteRequest write) {
        VariableAccessSpecification spec = write.getVariableAccessSpecification();
        List<OptionalDouble> values = new ArrayList<>();
        if (write.getListOfData() != null) {
            for (Data d : write.getListOfData().getData()) {
                values.add(firstStructureMember(d));
            }
        }
        return new ConfirmedRequest(
                invokeId,
                Service.WRITE,
                variables(spec),
                spec != null && spec.getVariableListName() != null,
                values.size(),
                values,
                null,
                null);
    }

    private static List<Variable> variables(VariableAccessSpecification spec) {
        List<Variable> out = new ArrayList<>();
        if (spec == null || spec.getListOfVariable() == null) {
            return out;
        }
        for (VariableDefs.SEQUENCE def : spec.getListOfVariable().getSEQUENCE()) {
            boolean alt = def.getAlternateAccess() != null;
            ObjectName name =
                    def.getVariableSpecification() != null
                            ? def.getVariableSpecification().getName()
                            : null;
            if (name != null && name.getDomainSpecific() != null) {
                ObjectName.DomainSpecific ds = name.getDomainSpecific();
                out.add(new Variable(ds.getDomainID().toString(), ds.getItemID().toString(), alt));
            } else {
                out.add(new Variable(null, null, alt));
            }
        }
        return out;
    }

    /**
     * Numeric value of the first member of a structure: boolean (1/0), integer, unsigned,
     * floating-point (32/64 bit, finite) or bit-string of up to 31 bits (Dbpos; first bit is the
     * most significant). Everything else yields empty.
     */
    private static OptionalDouble firstStructureMember(Data data) {
        if (data == null || data.getStructure() == null) {
            return OptionalDouble.empty();
        }
        List<Data> members = data.getStructure().getData();
        if (members.isEmpty()) {
            return OptionalDouble.empty();
        }
        return numeric(members.get(0));
    }

    private static OptionalDouble numeric(Data d) {
        if (d.getBool() != null) {
            return OptionalDouble.of(d.getBool().value ? 1 : 0);
        }
        if (d.getInteger() != null) {
            return OptionalDouble.of(d.getInteger().value.doubleValue());
        }
        if (d.getUnsigned() != null) {
            return OptionalDouble.of(d.getUnsigned().value.doubleValue());
        }
        if (d.getFloatingPoint() != null) {
            return floatingPoint(d.getFloatingPoint().value);
        }
        if (d.getBitString() != null) {
            return bitString(d.getBitString());
        }
        return OptionalDouble.empty();
    }

    /** MMS floating-point: exponent width octet followed by an IEEE 754 binary32/64 value. */
    private static OptionalDouble floatingPoint(byte[] v) {
        double result;
        if (v.length == 5 && v[0] == 8) {
            int bits = 0;
            for (int i = 1; i < 5; i++) {
                bits = (bits << 8) | (v[i] & 0xFF);
            }
            result = Float.intBitsToFloat(bits);
        } else if (v.length == 9 && v[0] == 11) {
            long bits = 0;
            for (int i = 1; i < 9; i++) {
                bits = (bits << 8) | (v[i] & 0xFF);
            }
            result = Double.longBitsToDouble(bits);
        } else {
            return OptionalDouble.empty();
        }
        return Double.isFinite(result) ? OptionalDouble.of(result) : OptionalDouble.empty();
    }

    private static OptionalDouble bitString(BerBitString bs) {
        if (bs.numBits < 1 || bs.numBits > 31 || bs.value == null) {
            return OptionalDouble.empty();
        }
        boolean[] bits = bs.getValueAsBooleans();
        long value = 0;
        for (int i = 0; i < bs.numBits && i < bits.length; i++) {
            value = (value << 1) | (bits[i] ? 1 : 0);
        }
        return OptionalDouble.of(value);
    }

    private static String kindOf(MMSpdu pdu) {
        if (pdu.getConfirmedResponsePDU() != null) return "confirmed-response";
        if (pdu.getConfirmedErrorPDU() != null) return "confirmed-error";
        if (pdu.getUnconfirmedPDU() != null) return "unconfirmed";
        if (pdu.getRejectPDU() != null) return "reject";
        if (pdu.getInitiateRequestPDU() != null) return "initiate-request";
        if (pdu.getInitiateResponsePDU() != null) return "initiate-response";
        if (pdu.getInitiateErrorPDU() != null) return "initiate-error";
        return "unknown";
    }

    /**
     * Best-effort invokeID of something that looks like a Confirmed-Request ({@code A0 len 02 len
     * value ...}), used to answer requests the generated codec cannot decode (e.g. Identify).
     */
    private static OptionalLong looseInvokeId(byte[] b) {
        return looseInvokeId(b, 0xA0);
    }

    private static OptionalLong looseInvokeId(byte[] b, int outerTag) {
        try {
            if (b.length < 5 || (b[0] & 0xFF) != outerTag) {
                return OptionalLong.empty();
            }
            int i = 1;
            int lenOctets = 1;
            if ((b[i] & 0x80) != 0) {
                lenOctets = 1 + (b[i] & 0x7F);
            }
            i += lenOctets;
            // invokeID: universal INTEGER in requests/responses, [0] IMPLICIT in Confirmed-Error
            int invokeTag = outerTag == TAG_CONFIRMED_ERROR ? 0x80 : 0x02;
            if ((b[i] & 0xFF) != invokeTag) {
                return OptionalLong.empty();
            }
            int n = b[i + 1] & 0xFF;
            if (n < 1 || n > 5 || i + 2 + n > b.length) {
                return OptionalLong.empty();
            }
            long v = 0;
            for (int k = 0; k < n; k++) {
                v = (v << 8) | (b[i + 2 + k] & 0xFF);
            }
            return OptionalLong.of(v);
        } catch (RuntimeException e) {
            return OptionalLong.empty();
        }
    }

    // --- Upstream PDUs ---

    /**
     * Classifies an upstream PDU without decoding it: Confirmed-Response ({@code A1}) and
     * Confirmed-Error ({@code A2}) with their invokeID, everything else as {@code OTHER}.
     */
    public static UpstreamHeader peekUpstream(byte[] bytes) {
        if (bytes.length > 0) {
            int tag = bytes[0] & 0xFF;
            if (tag == TAG_CONFIRMED_RESPONSE) {
                return new UpstreamHeader(
                        UpstreamKind.CONFIRMED_RESPONSE, looseInvokeId(bytes, tag));
            }
            if (tag == TAG_CONFIRMED_ERROR) {
                return new UpstreamHeader(UpstreamKind.CONFIRMED_ERROR, looseInvokeId(bytes, tag));
            }
        }
        return new UpstreamHeader(UpstreamKind.OTHER, OptionalLong.empty());
    }

    /** Decodes a GetNameList response; empty if {@code bytes} is not exactly one. */
    public static Optional<NameListResponse> decodeNameListResponse(byte[] bytes) {
        MMSpdu pdu = decodeStrict(bytes);
        if (pdu == null
                || pdu.getConfirmedResponsePDU() == null
                || pdu.getConfirmedResponsePDU().getService() == null
                || pdu.getConfirmedResponsePDU().getInvokeID() == null) {
            return Optional.empty();
        }
        GetNameListResponse response = pdu.getConfirmedResponsePDU().getService().getGetNameList();
        if (response == null) {
            return Optional.empty();
        }
        List<String> names = new ArrayList<>();
        if (response.getListOfIdentifier() != null) {
            for (Identifier id : response.getListOfIdentifier().getIdentifier()) {
                names.add(id.toString());
            }
        }
        boolean more = response.getMoreFollows() != null && response.getMoreFollows().value;
        return Optional.of(
                new NameListResponse(
                        pdu.getConfirmedResponsePDU().getInvokeID().longValue(), names, more));
    }

    /**
     * Members of a GetNamedVariableListAttributes response; empty if {@code bytes} is not exactly
     * one.
     */
    public static Optional<List<Variable>> decodeDataSetMembers(byte[] bytes) {
        MMSpdu pdu = decodeStrict(bytes);
        if (pdu == null
                || pdu.getConfirmedResponsePDU() == null
                || pdu.getConfirmedResponsePDU().getService() == null) {
            return Optional.empty();
        }
        GetNamedVariableListAttributesResponse response =
                pdu.getConfirmedResponsePDU().getService().getGetNamedVariableListAttributes();
        if (response == null) {
            return Optional.empty();
        }
        return Optional.of(defs(response.getListOfVariable()));
    }

    private static MMSpdu decodeStrict(byte[] bytes) {
        MMSpdu pdu = new MMSpdu();
        try {
            ByteArrayInputStream in = new ByteArrayInputStream(bytes);
            pdu.decode(in, null);
            if (in.available() != 0 || !Arrays.equals(encodeToBytes(pdu), bytes)) {
                return null;
            }
            return pdu;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * A copy of a GetNameList request PDU with {@code continueAfter} set, or empty if {@code
     * requestPdu} is not a GetNameList request.
     */
    public static Optional<byte[]> nameListContinuation(byte[] requestPdu, String continueAfter) {
        MMSpdu pdu = decodeStrict(requestPdu);
        if (pdu == null
                || pdu.getConfirmedRequestPDU() == null
                || pdu.getConfirmedRequestPDU().getService() == null
                || pdu.getConfirmedRequestPDU().getService().getGetNameList() == null) {
            return Optional.empty();
        }
        pdu.getConfirmedRequestPDU()
                .getService()
                .getGetNameList()
                .setContinueAfter(new Identifier(continueAfter.getBytes(StandardCharsets.UTF_8)));
        return Optional.of(encodeUnchecked(pdu));
    }

    // --- Encoding of locally generated PDUs ---

    /** Write-Response with {@code object-access-denied} for each of {@code items} items. */
    public static byte[] writeDenied(long invokeId, int items) {
        long[] codes = new long[items];
        Arrays.fill(codes, DATA_ACCESS_ERROR_OBJECT_ACCESS_DENIED);
        return writeDenied(invokeId, codes);
    }

    /** Write-Response with the given DataAccessError code per item. */
    public static byte[] writeDenied(long invokeId, long[] codes) {
        WriteResponse response = new WriteResponse();
        for (long code : codes) {
            WriteResponse.CHOICE choice = new WriteResponse.CHOICE();
            choice.setFailure(new DataAccessError(code));
            response.getCHOICE().add(choice);
        }
        ConfirmedServiceResponse service = new ConfirmedServiceResponse();
        service.setWrite(response);
        return confirmedResponse(invokeId, service);
    }

    /** Read-Response with a failure of {@code object-access-denied} for each of {@code items}. */
    public static byte[] readDenied(long invokeId, int items) {
        long[] codes = new long[items];
        Arrays.fill(codes, DATA_ACCESS_ERROR_OBJECT_ACCESS_DENIED);
        return readDenied(invokeId, codes);
    }

    /** Read-Response with the given DataAccessError code per item. */
    public static byte[] readDenied(long invokeId, long[] codes) {
        ReadResponse.ListOfAccessResult list = new ReadResponse.ListOfAccessResult();
        for (long code : codes) {
            AccessResult result = new AccessResult();
            result.setFailure(new DataAccessError(code));
            list.getAccessResult().add(result);
        }
        ReadResponse response = new ReadResponse();
        response.setListOfAccessResult(list);
        ConfirmedServiceResponse service = new ConfirmedServiceResponse();
        service.setRead(response);
        return confirmedResponse(invokeId, service);
    }

    /**
     * Confirmed-Error PDU with service error class {@code access} = {@code object-access-denied}
     * and the given description.
     */
    public static byte[] serviceErrorDenied(long invokeId, String description) {
        return serviceErrorAccess(invokeId, SERVICE_ERROR_ACCESS_OBJECT_ACCESS_DENIED, description);
    }

    /** Like {@link #serviceErrorDenied} but with {@code object-non-existent}. */
    public static byte[] serviceErrorNonExistent(long invokeId, String description) {
        return serviceErrorAccess(invokeId, SERVICE_ERROR_ACCESS_OBJECT_NON_EXISTENT, description);
    }

    /** GetNameList-Response with the given names. */
    public static byte[] nameListResponse(long invokeId, List<String> names, boolean moreFollows) {
        GetNameListResponse.ListOfIdentifier list = new GetNameListResponse.ListOfIdentifier();
        for (String name : names) {
            list.getIdentifier().add(new Identifier(name.getBytes(StandardCharsets.UTF_8)));
        }
        GetNameListResponse response = new GetNameListResponse();
        response.setListOfIdentifier(list);
        response.setMoreFollows(new com.beanit.iec61850bean.internal.BerBoolean(moreFollows));
        ConfirmedServiceResponse service = new ConfirmedServiceResponse();
        service.setGetNameList(response);
        return confirmedResponse(invokeId, service);
    }

    private static byte[] serviceErrorAccess(long invokeId, long accessCode, String description) {
        ServiceError.ErrorClass errorClass = new ServiceError.ErrorClass();
        errorClass.setAccess(new BerInteger(accessCode));
        ServiceError serviceError = new ServiceError();
        serviceError.setErrorClass(errorClass);
        serviceError.setAdditionalDescription(new BerVisibleString(description));
        ConfirmedErrorPDU error = new ConfirmedErrorPDU();
        error.setInvokeID(new Unsigned32(invokeId));
        error.setServiceError(serviceError);
        MMSpdu pdu = new MMSpdu();
        pdu.setConfirmedErrorPDU(error);
        return encodeUnchecked(pdu);
    }

    private static byte[] confirmedResponse(long invokeId, ConfirmedServiceResponse service) {
        ConfirmedResponsePDU response = new ConfirmedResponsePDU();
        response.setInvokeID(new Unsigned32(invokeId));
        response.setService(service);
        MMSpdu pdu = new MMSpdu();
        pdu.setConfirmedResponsePDU(response);
        return encodeUnchecked(pdu);
    }

    private static byte[] encodeToBytes(MMSpdu pdu) throws IOException {
        ReverseByteArrayOutputStream out = new ReverseByteArrayOutputStream(1024, true);
        pdu.encode(out);
        return out.getArray();
    }

    private static byte[] encodeUnchecked(MMSpdu pdu) {
        try {
            return encodeToBytes(pdu);
        } catch (IOException e) {
            throw new IllegalStateException("MMS PDU encoding failed", e);
        }
    }
}
