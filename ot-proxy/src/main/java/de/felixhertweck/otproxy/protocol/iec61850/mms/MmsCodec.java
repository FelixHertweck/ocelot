package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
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
import com.beanit.iec61850bean.internal.mms.asn1.DeleteNamedVariableListRequest;
import com.beanit.iec61850bean.internal.mms.asn1.GetNameListRequest;
import com.beanit.iec61850bean.internal.mms.asn1.MMSpdu;
import com.beanit.iec61850bean.internal.mms.asn1.ObjectName;
import com.beanit.iec61850bean.internal.mms.asn1.ReadRequest;
import com.beanit.iec61850bean.internal.mms.asn1.ReadResponse;
import com.beanit.iec61850bean.internal.mms.asn1.RejectPDU;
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
 * {@link Undecodable}, which the policy layer must treat as hostile. The single tolerated
 * difference is the content octet of a BOOLEAN (see {@link #sameExceptBooleanTrue}).
 *
 * <p>Every MMS Identifier of a request must consist of {@code [A-Za-z0-9_$]} only (ISO 9506
 * Identifier character set); anything else (e.g. a NUL byte that a C-based IED would treat as end
 * of string) makes the request undecodable. invokeIDs are Unsigned32: accepted only as canonical
 * BER INTEGERs in {@code 0..2^32-1}, and echoed as that number in locally generated answers.
 */
public final class MmsCodec {

    /** ISO 9506 DataAccessError {@code object-access-denied}. */
    public static final long DATA_ACCESS_ERROR_OBJECT_ACCESS_DENIED = 3;

    /** ISO 9506 ServiceError class {@code access}, value {@code object-access-denied}. */
    public static final long SERVICE_ERROR_ACCESS_OBJECT_ACCESS_DENIED = 3;

    /** ISO 9506 DataAccessError {@code object-non-existent}. */
    public static final long DATA_ACCESS_ERROR_OBJECT_NON_EXISTENT = 10;

    /** ISO 9506 RejectPDU reason confirmed-requestPDU {@code invalid-invokeID}. */
    public static final long REJECT_INVALID_INVOKE_ID = 3;

    private static final long UNSIGNED32_MAX = 0xFFFF_FFFFL;

    private static final int TAG_CONFIRMED_REQUEST = 0xA0;

    /**
     * Tags of every BOOLEAN in the MMS ASN.1 module used by the generated codec (all context
     * specific, primitive): {@code [0]} (ReadRequest.specificationWithResult, mmsDeletable,
     * TypeDescription packed), {@code [1]} (moreFollows), {@code [3]} (Data.boolean), {@code [12]}
     * (TypeDescription binary-time).
     */
    private static final int[] BOOLEAN_TAGS = {0x80, 0x81, 0x83, 0x8C};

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
     */
    public record ConfirmedRequest(
            long invokeId,
            Service service,
            List<Variable> variables,
            Variable dataSet,
            int dataCount,
            List<OptionalDouble> controlValues)
            implements Pdu {

        ConfirmedRequest(long invokeId, Service service) {
            this(invokeId, service, List.of(), null, 0, List.of());
        }
    }

    /** MMS Conclude-Request. */
    public record ConcludeRequest() implements Pdu {}

    /** A well-formed MMS PDU of any other kind (unconfirmed, reject, initiate, ...). */
    public record OtherPdu(String kind) implements Pdu {}

    /**
     * Bytes that did not decode (or did not round-trip).
     *
     * @param confirmedRequestInvokeId set if the bytes at least look like a Confirmed-Request with
     *     a valid invokeID, so that the policy layer can answer it
     * @param invalidInvokeId the bytes look like a Confirmed-Request whose invokeID is not a
     *     canonical Unsigned32 (negative, longer than 32 bits, non-minimal); such a request can
     *     only be answered with a Reject without originalInvokeID
     */
    public record Undecodable(
            String reason, OptionalLong confirmedRequestInvokeId, boolean invalidInvokeId)
            implements Pdu {}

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
            pdu.decode(in, null);
            if (in.available() != 0) {
                return undecodable("trailing bytes after MMS PDU", bytes);
            }
            if (!sameExceptBooleanTrue(bytes, encodeToBytes(pdu))) {
                return undecodable("non-canonical or partially ignored encoding", bytes);
            }
        } catch (IOException | RuntimeException e) {
            return identifyOrStatus(bytes)
                    .orElseGet(() -> undecodable("decode error: " + e.getMessage(), bytes));
        }
        if (pdu.getConfirmedRequestPDU() != null) {
            try {
                return toConfirmedRequest(pdu.getConfirmedRequestPDU(), bytes);
            } catch (MalformedException e) {
                return undecodable(e.getMessage(), bytes);
            }
        }
        if (pdu.getConcludeRequestPDU() != null) {
            return new ConcludeRequest();
        }
        return new OtherPdu(kindOf(pdu));
    }

    private static Pdu undecodable(String reason, byte[] bytes) {
        RawInvokeId raw = rawInvokeId(bytes);
        return new Undecodable(reason, raw.value(), raw.present() && raw.value().isEmpty());
    }

    private static Pdu toConfirmedRequest(ConfirmedRequestPDU req, byte[] bytes) {
        if (req.getInvokeID() == null || req.getService() == null) {
            return undecodable("confirmed request without invokeID or service", bytes);
        }
        OptionalLong checkedId = unsigned32(req.getInvokeID().value);
        if (checkedId.isEmpty()) {
            return new Undecodable("invokeID is not an Unsigned32", OptionalLong.empty(), true);
        }
        long invokeId = checkedId.getAsLong();
        ConfirmedServiceRequest svc = req.getService();
        if (svc.getRead() != null) {
            return readRequest(invokeId, svc.getRead());
        }
        if (svc.getWrite() != null) {
            return writeRequest(invokeId, svc.getWrite());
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
        return new ConfirmedRequest(invokeId, service, members, null, 0, List.of());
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
            // canonical Unsigned32 only (rejects negative, over-long and non-minimal invokeIDs)
            OptionalLong id = canonicalUnsigned32(b, 4, n);
            if (id.isEmpty()) {
                return Optional.empty();
            }
            int serviceAt = 4 + n;
            long invokeId = id.getAsLong();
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
                invokeId, Service.READ, variables(spec), dataSet(spec), 0, List.of());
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
                invokeId, Service.WRITE, variables(spec), dataSet(spec), values.size(), values);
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
     * The invokeID field of something that looks like a Confirmed-Request ({@code A0 len 02 len
     * value ...}). Used to answer requests the generated codec cannot decode.
     *
     * @param present the PDU has the outer tag and an invokeID TLV header
     * @param value the invokeID if it is a canonical Unsigned32
     */
    private record RawInvokeId(boolean present, OptionalLong value) {
        static final RawInvokeId ABSENT = new RawInvokeId(false, OptionalLong.empty());
    }

    private static RawInvokeId rawInvokeId(byte[] b) {
        try {
            if (b.length < 4 || (b[0] & 0xFF) != TAG_CONFIRMED_REQUEST) {
                return RawInvokeId.ABSENT;
            }
            int at = 1 + ((b[1] & 0x80) != 0 ? 1 + (b[1] & 0x7F) : 1);
            if (at + 1 >= b.length || (b[at] & 0xFF) != 0x02) {
                return RawInvokeId.ABSENT;
            }
            int n = b[at + 1] & 0xFF;
            if (n > 0x7F || at + 2 + n > b.length) {
                return new RawInvokeId(true, OptionalLong.empty());
            }
            return new RawInvokeId(true, canonicalUnsigned32(b, at + 2, n));
        } catch (RuntimeException e) {
            return RawInvokeId.ABSENT;
        }
    }

    /**
     * Interprets {@code n} content octets of a BER INTEGER at {@code off} as an Unsigned32: only
     * minimal two's complement encodings of {@code 0..2^32-1} are accepted. This is the one
     * representation of invokeIDs in both directions; {@code 02 01 FF} (-1) is rejected rather than
     * read as 255.
     */
    static OptionalLong canonicalUnsigned32(byte[] b, int off, int n) {
        if (n < 1 || n > 5 || off + n > b.length) {
            return OptionalLong.empty();
        }
        if ((b[off] & 0x80) != 0) {
            return OptionalLong.empty(); // negative
        }
        if (n > 1 && b[off] == 0 && (b[off + 1] & 0x80) == 0) {
            return OptionalLong.empty(); // non-minimal leading zero
        }
        if (n == 5 && b[off] != 0) {
            return OptionalLong.empty(); // more than 32 bits
        }
        long v = 0;
        for (int k = 0; k < n; k++) {
            v = (v << 8) | (b[off + k] & 0xFF);
        }
        return v <= UNSIGNED32_MAX ? OptionalLong.of(v) : OptionalLong.empty();
    }

    /**
     * Compares a received PDU with the re-encoding of its decoded form. They must be identical,
     * except for one kind of octet: the content octet of a BOOLEAN TRUE sent as {@code FF} (DER, as
     * libiec61850 encodes it) where the re-encoding has {@code 01} ({@code BerBoolean} decodes any
     * non-zero octet as true and always re-encodes {@code 01}). The tolerated wire values of TRUE
     * are therefore exactly {@code 01} and {@code FF}; any other non-zero octet stays a mismatch,
     * because a receiver could read it differently (e.g. as a bit pattern rather than a truth
     * value).
     *
     * <p>Why this tolerance cannot hide anything else: the original is walked as a BER TLV tree and
     * a difference is accepted only at the content octet of a <em>primitive</em> TLV whose
     * one-octet tag is one of {@link #BOOLEAN_TAGS}, whose length octet is {@code 01}, where the
     * re-encoding has {@code 01} and the original {@code FF}. All other octets (tags, lengths,
     * every other content) must be equal, so the TLV structure is identical. The other types that
     * use those tags in the MMS module (INTEGER/Unsigned, ENUMERATED, Identifier and other strings,
     * OCTET STRING time values) re-encode a one-octet content unchanged, so a difference there can
     * only come from a BOOLEAN.
     */
    static boolean sameExceptBooleanTrue(byte[] original, byte[] reencoded) {
        if (Arrays.equals(original, reencoded)) {
            return true;
        }
        if (original.length != reencoded.length) {
            return false;
        }
        boolean[] booleanContent = new boolean[original.length];
        if (!markBooleanContent(original, 0, original.length, booleanContent, 0)) {
            return false;
        }
        for (int i = 0; i < original.length; i++) {
            if (original[i] != reencoded[i]
                    && !(booleanContent[i] && original[i] == (byte) 0xFF && reencoded[i] == 1)) {
                return false;
            }
        }
        return true;
    }

    /** Marks content octets of one-octet primitive BOOLEAN-tagged TLVs; false if not valid BER. */
    private static boolean markBooleanContent(
            byte[] b, int from, int to, boolean[] marks, int depth) {
        if (depth > 64) {
            return false;
        }
        int i = from;
        while (i < to) {
            int tag = b[i] & 0xFF;
            boolean constructed = (tag & 0x20) != 0;
            boolean singleOctetTag = (tag & 0x1F) != 0x1F;
            i++;
            if (!singleOctetTag) {
                while (i < to && (b[i] & 0x80) != 0) {
                    i++;
                }
                i++;
            }
            if (i >= to) {
                return false;
            }
            int len = b[i] & 0xFF;
            i++;
            if (len == 0x80) {
                return false; // indefinite length
            }
            if (len > 0x80) {
                int octets = len & 0x7F;
                if (octets > 3 || i + octets > to) {
                    return false;
                }
                len = 0;
                for (int k = 0; k < octets; k++) {
                    len = (len << 8) | (b[i++] & 0xFF);
                }
            }
            if (len > to - i) {
                return false;
            }
            if (constructed) {
                if (!markBooleanContent(b, i, i + len, marks, depth + 1)) {
                    return false;
                }
            } else if (singleOctetTag && len == 1 && isBooleanTag(tag)) {
                marks[i] = true;
            }
            i += len;
        }
        return i == to;
    }

    private static boolean isBooleanTag(int tag) {
        for (int t : BOOLEAN_TAGS) {
            if (t == tag) {
                return true;
            }
        }
        return false;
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

    /**
     * Reject PDU for a Confirmed-Request whose invokeID cannot be echoed (not an Unsigned32):
     * {@code confirmed-requestPDU invalid-invokeID}, without originalInvokeID.
     */
    public static byte[] rejectInvalidInvokeId() {
        RejectPDU.RejectReason reason = new RejectPDU.RejectReason();
        reason.setConfirmedRequestPDU(new BerInteger(REJECT_INVALID_INVOKE_ID));
        RejectPDU reject = new RejectPDU();
        reject.setRejectReason(reason);
        MMSpdu pdu = new MMSpdu();
        pdu.setRejectPDU(reject);
        return encodeUnchecked(pdu);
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
