package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;

import com.beanit.asn1bean.ber.ReverseByteArrayOutputStream;
import com.beanit.asn1bean.ber.types.BerBitString;
import com.beanit.asn1bean.ber.types.BerInteger;
import com.beanit.asn1bean.ber.types.string.BerVisibleString;
import com.beanit.iec61850bean.internal.BerBoolean;
import com.beanit.iec61850bean.internal.mms.asn1.AccessResult;
import com.beanit.iec61850bean.internal.mms.asn1.ConfirmedErrorPDU;
import com.beanit.iec61850bean.internal.mms.asn1.ConfirmedRequestPDU;
import com.beanit.iec61850bean.internal.mms.asn1.ConfirmedResponsePDU;
import com.beanit.iec61850bean.internal.mms.asn1.ConfirmedServiceRequest;
import com.beanit.iec61850bean.internal.mms.asn1.ConfirmedServiceResponse;
import com.beanit.iec61850bean.internal.mms.asn1.Data;
import com.beanit.iec61850bean.internal.mms.asn1.DataAccessError;
import com.beanit.iec61850bean.internal.mms.asn1.DefineNamedVariableListRequest;
import com.beanit.iec61850bean.internal.mms.asn1.DeleteNamedVariableListRequest;
import com.beanit.iec61850bean.internal.mms.asn1.GetNameListRequest;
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
 * <p>Decoding is fail-closed: anything the library cannot decode, trailing bytes, an invalid
 * invokeID or an invalid identifier makes the PDU {@link Undecodable}. A decoded confirmed request
 * carries its re-encoding ({@link ConfirmedRequest#encoded()}), which is what gets forwarded, so
 * the IED receives exactly what was decoded and checked (e.g. a BOOLEAN TRUE sent as {@code FF} is
 * forwarded as {@code 01}). Identify and Status, which the library cannot decode, are the
 * exception: they are recognised by their fixed short shape and forwarded as received.
 *
 * <p>Every MMS Identifier of a request must consist of {@code [A-Za-z0-9_$]} only (ISO 9506
 * Identifier character set); anything else (e.g. a NUL byte that a C-based IED would treat as end
 * of string) makes the request undecodable. invokeIDs are Unsigned32 ({@code 0..2^32-1}).
 */
public final class MmsCodec {

    /** ISO 9506 DataAccessError {@code object-access-denied}. */
    public static final long DATA_ACCESS_ERROR_OBJECT_ACCESS_DENIED = 3;

    /** ISO 9506 ServiceError class {@code access}, value {@code object-access-denied}. */
    public static final long SERVICE_ERROR_ACCESS_OBJECT_ACCESS_DENIED = 3;

    /** ISO 9506 DataAccessError {@code object-non-existent}. */
    public static final long DATA_ACCESS_ERROR_OBJECT_NON_EXISTENT = 10;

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
     * @param variables the list-of-variable entries (Read/Write, and the members of
     *     DefineNamedVariableList; else empty)
     * @param dataSet Read/Write only: the named variable list (data set) that is addressed instead
     *     of variables, else {@code null}; {@code domainId} is {@code null} unless it is
     *     domain-specific
     * @param dataCount Write only: number of data elements
     * @param controlValues Write only: per data element the numeric value of the first member of a
     *     structure (ctlVal of Oper/SBOw/Cancel), empty where the element is not such a structure
     *     or its first member has no supported numeric type
     * @param encoded the bytes to forward to the IED if the request is allowed
     */
    public record ConfirmedRequest(
            long invokeId,
            Service service,
            List<Variable> variables,
            Variable dataSet,
            int dataCount,
            List<OptionalDouble> controlValues,
            byte[] encoded)
            implements Pdu {

        ConfirmedRequest(long invokeId, Service service, byte[] encoded) {
            this(invokeId, service, List.of(), null, 0, List.of(), encoded);
        }
    }

    /** MMS Conclude-Request. */
    public record ConcludeRequest() implements Pdu {}

    /** A well-formed MMS PDU of any other kind (unconfirmed, reject, initiate, ...). */
    public record OtherPdu(String kind) implements Pdu {}

    /** Bytes that did not decode, or decoded to something the policy must not accept. */
    public record Undecodable(String reason) implements Pdu {}

    /** Thrown while converting a decoded request whose content the policy must not accept. */
    private static final class MalformedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        MalformedException(String message) {
            super(message, null, false, false);
        }
    }

    // --- Decoding ---

    public static Pdu decode(byte[] bytes) {
        MMSpdu pdu = new MMSpdu();
        try {
            ByteArrayInputStream in = new ByteArrayInputStream(bytes);
            pdu.decode(in);
            if (in.available() != 0) {
                return new Undecodable("trailing bytes after MMS PDU");
            }
        } catch (IOException | RuntimeException e) {
            return identifyOrStatus(bytes)
                    .orElseGet(() -> new Undecodable("decode error: " + e.getMessage()));
        }
        if (pdu.getConfirmedRequestPDU() != null) {
            try {
                return toConfirmedRequest(pdu.getConfirmedRequestPDU(), encodeUnchecked(pdu));
            } catch (MalformedException e) {
                return new Undecodable(e.getMessage());
            }
        }
        if (pdu.getConcludeRequestPDU() != null) {
            return new ConcludeRequest();
        }
        return new OtherPdu(kindOf(pdu));
    }

    private static Pdu toConfirmedRequest(ConfirmedRequestPDU req, byte[] encoded) {
        if (req.getInvokeID() == null || req.getService() == null) {
            throw new MalformedException("confirmed request without invokeID or service");
        }
        OptionalLong checkedId = unsigned32(req.getInvokeID().value);
        if (checkedId.isEmpty()) {
            throw new MalformedException("invokeID is not an Unsigned32");
        }
        long invokeId = checkedId.getAsLong();
        ConfirmedServiceRequest svc = req.getService();
        if (svc.getRead() != null) {
            return readRequest(invokeId, svc.getRead(), encoded);
        }
        if (svc.getWrite() != null) {
            return writeRequest(invokeId, svc.getWrite(), encoded);
        }
        Service service = otherService(svc);
        List<Variable> members = List.of();
        // The names of these requests are not interpreted, but every Identifier in them must be
        // valid (a bad one makes the request undecodable and denied).
        switch (service) {
            case GET_VARIABLE_ACCESS_ATTRIBUTES ->
                    variable(svc.getGetVariableAccessAttributes().getName(), false);
            case GET_NAMED_VARIABLE_LIST_ATTRIBUTES ->
                    variable(svc.getGetNamedVariableListAttributes(), false);
            case DEFINE_NAMED_VARIABLE_LIST -> {
                DefineNamedVariableListRequest define = svc.getDefineNamedVariableList();
                variable(define.getVariableListName(), false);
                members = defs(define.getListOfVariable());
            }
            case DELETE_NAMED_VARIABLE_LIST -> validate(svc.getDeleteNamedVariableList());
            case GET_NAME_LIST -> validate(svc.getGetNameList());
            default -> {}
        }
        return new ConfirmedRequest(invokeId, service, members, null, 0, List.of(), encoded);
    }

    private static void validate(GetNameListRequest req) {
        if (req.getContinueAfter() != null) {
            identifier(req.getContinueAfter());
        }
        if (req.getObjectScope() != null && req.getObjectScope().getDomainSpecific() != null) {
            identifier(req.getObjectScope().getDomainSpecific());
        }
    }

    private static void validate(DeleteNamedVariableListRequest req) {
        if (req.getListOfVariableListName() != null) {
            for (ObjectName name : req.getListOfVariableListName().getObjectName()) {
                variable(name, false);
            }
        }
        if (req.getDomainName() != null && req.getDomainName().getBasic() != null) {
            identifier(req.getDomainName().getBasic());
        }
    }

    /** Converts an ObjectName, validating every Identifier in it. */
    private static Variable variable(ObjectName name, boolean alternateAccess) {
        if (name == null) {
            return new Variable(null, null, alternateAccess);
        }
        if (name.getDomainSpecific() != null) {
            ObjectName.DomainSpecific ds = name.getDomainSpecific();
            if (ds.getDomainID() == null || ds.getItemID() == null) {
                throw new MalformedException("incomplete domain-specific name");
            }
            return new Variable(
                    identifier(ds.getDomainID()), identifier(ds.getItemID()), alternateAccess);
        }
        if (name.getVmdSpecific() != null) {
            identifier(name.getVmdSpecific());
        } else if (name.getAaSpecific() != null) {
            identifier(name.getAaSpecific());
        }
        return new Variable(null, null, alternateAccess);
    }

    /**
     * The Identifier as a String if every octet is in {@code [A-Za-z0-9_$]} (ISO 9506 Identifier
     * character set) and it is not empty; otherwise the request is malformed. This rules out NUL
     * and any other octet that the IED could interpret differently from the policy (e.g. a C string
     * ending at {@code \0}).
     */
    private static String identifier(BerVisibleString id) {
        if (!isValidIdentifier(id.value)) {
            throw new MalformedException("MMS identifier with characters outside [A-Za-z0-9_$]");
        }
        return new String(id.value, StandardCharsets.US_ASCII);
    }

    /** True if {@code value} is a non-empty ISO 9506 Identifier ({@code [A-Za-z0-9_$]+}). */
    static boolean isValidIdentifier(byte[] value) {
        if (value == null || value.length == 0) {
            return false;
        }
        for (byte b : value) {
            if (!isIdentifierChar(b)) {
                return false;
            }
        }
        return true;
    }

    /** Like {@link #isValidIdentifier(byte[])} for a String. */
    public static boolean isValidIdentifier(String value) {
        return value != null
                && !value.isEmpty()
                && value.chars().allMatch(MmsCodec::isIdentifierChar);
    }

    private static boolean isIdentifierChar(int c) {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '_'
                || c == '$';
    }

    /** {@code value} if it lies in {@code 0..2^32-1}, else empty. */
    static OptionalLong unsigned32(BigInteger value) {
        if (value == null || value.signum() < 0 || value.bitLength() > 32) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(value.longValue());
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
     * generated codec. Recognised only for exactly this short shape; anything else stays
     * undecodable. They are forwarded as received (they cannot write anything).
     */
    private static Optional<Pdu> identifyOrStatus(byte[] b) {
        if (b.length < 7 || (b[0] & 0xFF) != 0xA0 || b[1] != b.length - 2 || b[2] != 0x02) {
            return Optional.empty();
        }
        int n = b[3];
        int serviceAt = 4 + n;
        if (n < 1 || n > 5 || serviceAt >= b.length) {
            return Optional.empty();
        }
        OptionalLong id = unsigned32(new BigInteger(b, 4, n));
        if (id.isEmpty()) {
            return Optional.empty();
        }
        int remaining = b.length - serviceAt;
        if (remaining == 2 && (b[serviceAt] & 0xFF) == 0x82 && b[serviceAt + 1] == 0) {
            return Optional.of(new ConfirmedRequest(id.getAsLong(), Service.IDENTIFY, b));
        }
        if (remaining == 3 && (b[serviceAt] & 0xFF) == 0x80 && b[serviceAt + 1] == 1) {
            return Optional.of(new ConfirmedRequest(id.getAsLong(), Service.STATUS, b));
        }
        return Optional.empty();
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

    private static Pdu readRequest(long invokeId, ReadRequest read, byte[] encoded) {
        VariableAccessSpecification spec = read.getVariableAccessSpecification();
        return new ConfirmedRequest(
                invokeId, Service.READ, variables(spec), dataSet(spec), 0, List.of(), encoded);
    }

    private static Pdu writeRequest(long invokeId, WriteRequest write, byte[] encoded) {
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
                dataSet(spec),
                values.size(),
                values,
                encoded);
    }

    /**
     * Re-encodes a write request with the {@code Test} member of the given control structures set.
     * {@code Test} is found by position from the end, as {@code operTm} is optional: Oper and SBOw
     * end in {@code Test, Check}, Cancel ends in {@code Test}.
     *
     * @param encoded {@link ConfirmedRequest#encoded()} of a write request
     * @param controlItems indices of the data elements that are Oper, SBOw or Cancel structures
     * @return the request to forward, or empty if one of the items has no {@code Test} member there
     */
    static Optional<byte[]> withTestFlag(byte[] encoded, List<Integer> controlItems) {
        MMSpdu pdu = new MMSpdu();
        try {
            pdu.decode(new ByteArrayInputStream(encoded));
        } catch (IOException e) {
            throw new IllegalStateException("re-encoded MMS PDU does not decode", e);
        }
        List<Data> data =
                pdu.getConfirmedRequestPDU().getService().getWrite().getListOfData().getData();
        for (int item : controlItems) {
            Data test = item < data.size() ? testMember(data.get(item)) : null;
            if (test == null) {
                return Optional.empty();
            }
            test.setBool(new BerBoolean(true));
        }
        return Optional.of(encodeUnchecked(pdu));
    }

    private static Data testMember(Data control) {
        if (control.getStructure() == null) {
            return null;
        }
        List<Data> members = control.getStructure().getData();
        int index = members.size() - 1;
        if (index > 0 && members.get(index).getBitString() != null) {
            index--; // Check
        }
        // Index 0 is ctlVal, which must never be taken for Test.
        return index > 0 && members.get(index).getBool() != null ? members.get(index) : null;
    }

    private static Variable dataSet(VariableAccessSpecification spec) {
        return spec != null && spec.getVariableListName() != null
                ? variable(spec.getVariableListName(), false)
                : null;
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
            out.add(variable(name, alt));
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
            // MMS integers are at most 64 bit (IEC 61850 INT64)
            BigInteger v = d.getInteger().value;
            return v.bitLength() > 63 ? OptionalDouble.empty() : OptionalDouble.of(v.doubleValue());
        }
        if (d.getUnsigned() != null) {
            // BER INTEGER is two's complement: "86 01 FF" is -1, which an IED reading the octets
            // as unsigned would see as 255. Only canonical non-negative values up to 32 bit
            // (IEC 61850 INT32U) are accepted, so policy and IED agree on the number.
            OptionalLong v = unsigned32(d.getUnsigned().value);
            return v.isPresent() ? OptionalDouble.of(v.getAsLong()) : OptionalDouble.empty();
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
            result = ByteBuffer.wrap(v, 1, 4).getFloat();
        } else if (v.length == 9 && v[0] == 11) {
            result = ByteBuffer.wrap(v, 1, 8).getDouble();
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

    // --- Encoding of locally generated PDUs ---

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
