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
import java.util.OptionalInt;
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
import com.beanit.iec61850bean.internal.mms.asn1.GetNameListResponse;
import com.beanit.iec61850bean.internal.mms.asn1.GetNamedVariableListAttributesResponse;
import com.beanit.iec61850bean.internal.mms.asn1.Identifier;
import com.beanit.iec61850bean.internal.mms.asn1.MMSpdu;
import com.beanit.iec61850bean.internal.mms.asn1.ObjectName;
import com.beanit.iec61850bean.internal.mms.asn1.ReadRequest;
import com.beanit.iec61850bean.internal.mms.asn1.ReadResponse;
import com.beanit.iec61850bean.internal.mms.asn1.RejectPDU;
import com.beanit.iec61850bean.internal.mms.asn1.ServiceError;
import com.beanit.iec61850bean.internal.mms.asn1.Unsigned32;
import com.beanit.iec61850bean.internal.mms.asn1.VariableAccessSpecification;
import com.beanit.iec61850bean.internal.mms.asn1.VariableDefs;
import com.beanit.iec61850bean.internal.mms.asn1.VariableSpecification;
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
 * BER INTEGERs in {@code 0..2^32-1}, and represented as that number in both directions.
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

    /** DeleteNamedVariableList scopeOfDelete {@code specific} (the ASN.1 default). */
    public static final long DELETE_SCOPE_SPECIFIC = 0;

    /** ISO 9506 RejectPDU reason confirmed-requestPDU {@code invalid-invokeID}. */
    public static final long REJECT_INVALID_INVOKE_ID = 3;

    private static final long UNSIGNED32_MAX = 0xFFFF_FFFFL;

    private static final int TAG_CONFIRMED_REQUEST = 0xA0;
    private static final int TAG_CONFIRMED_RESPONSE = 0xA1;
    private static final int TAG_CONFIRMED_ERROR = 0xA2;
    private static final int TAG_REJECT = 0xA4;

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
        IDENTIFY(2),
        STATUS(0),
        GET_NAME_LIST(1),
        READ(4),
        WRITE(5),
        GET_VARIABLE_ACCESS_ATTRIBUTES(6),
        DEFINE_NAMED_VARIABLE_LIST(11),
        GET_NAMED_VARIABLE_LIST_ATTRIBUTES(12),
        DELETE_NAMED_VARIABLE_LIST(13),
        FILE_OPEN(72),
        FILE_READ(73),
        FILE_CLOSE(74),
        FILE_DELETE(76),
        FILE_DIRECTORY(77),
        /** Decoded, but none of the known services was selected. */
        UNKNOWN(-1);

        private final int responseTag;

        Service(int responseTag) {
            this.responseTag = responseTag;
        }

        /**
         * Context tag number of this service in ConfirmedServiceResponse (ISO 9506-2), {@code -1}
         * for {@link #UNKNOWN}.
         */
        public int responseTag() {
            return responseTag;
        }
    }

    /**
     * One variable of a Read/Write request. {@code domainId} is {@code null} unless the name is
     * domain-specific; vmd-specific, aa-specific or missing names have {@code domainId == null}.
     */
    public record Variable(String domainId, String itemId, boolean alternateAccess) {}

    /**
     * An ObjectName with its scope. {@code domainId} is set iff {@code scope == DOMAIN}; {@code
     * itemId} is the item (domain scope) or the identifier (VMD / AA scope); both {@code null} for
     * {@link Scope#UNKNOWN}.
     */
    public record NamedObject(Scope scope, String domainId, String itemId) {}

    /**
     * Relevant parts of a DeleteNamedVariableList request.
     *
     * @param scope scopeOfDelete ({@link #DELETE_SCOPE_SPECIFIC} if absent), {@code -1} if it is
     *     not a small non-negative number
     * @param names listOfVariableListName (empty if absent)
     * @param domainName true if the {@code domainName} field is present
     */
    public record DeleteQuery(long scope, List<NamedObject> names, boolean domainName) {}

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
     * @param stringValues Write only: per data element its octets (ISO-8859-1, one char per octet)
     *     if it is a VisibleString, else empty (e.g. an RCB's {@code DatSet})
     * @param name GetVariableAccessAttributes: the variable; GetNamedVariableListAttributes and
     *     DefineNamedVariableList: the data set; else {@code null}. Non domain-specific names have
     *     {@code domainId == null}.
     * @param nameList GetNameList only, else {@code null}
     * @param listName DefineNamedVariableList: the new data set name with its scope, else {@code
     *     null}
     * @param delete DeleteNamedVariableList only, else {@code null}
     */
    public record ConfirmedRequest(
            long invokeId,
            Service service,
            List<Variable> variables,
            boolean variableListName,
            int dataCount,
            List<OptionalDouble> controlValues,
            List<Optional<String>> stringValues,
            Variable name,
            NameListQuery nameList,
            NamedObject listName,
            DeleteQuery delete)
            implements Pdu {

        ConfirmedRequest(long invokeId, Service service) {
            this(
                    invokeId, service, List.of(), false, 0, List.of(), List.of(), null, null, null,
                    null);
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
     * @param continueAfter the {@code continueAfter} name, {@code null} if absent
     */
    public record NameListQuery(
            long objectClass, Scope scope, String domainId, String continueAfter) {}

    /** Decoded GetNameList response. */
    public record NameListResponse(long invokeId, List<String> names, boolean moreFollows) {}

    /** Kind of an upstream PDU as far as the proxy needs to know without decoding it. */
    public enum UpstreamKind {
        CONFIRMED_RESPONSE,
        CONFIRMED_ERROR,
        REJECT,
        OTHER
    }

    /**
     * First-level look at an upstream PDU.
     *
     * @param invokeId the invokeID of a Confirmed-Response/-Error or the originalInvokeID of a
     *     Reject; empty if absent or not a canonical Unsigned32
     * @param serviceTag Confirmed-Response only: the context tag number of the service response
     *     (compare with {@link Service#responseTag()}); empty otherwise or if unreadable
     */
    public record UpstreamHeader(
            UpstreamKind kind, OptionalLong invokeId, OptionalInt serviceTag) {}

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
        RawInvokeId raw = rawInvokeId(bytes, TAG_CONFIRMED_REQUEST);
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
        Variable name = null;
        List<Variable> members = List.of();
        NameListQuery nameList = null;
        NamedObject listName = null;
        DeleteQuery delete = null;
        if (service == Service.GET_VARIABLE_ACCESS_ATTRIBUTES) {
            name = variable(svc.getGetVariableAccessAttributes().getName(), false);
        } else if (service == Service.GET_NAMED_VARIABLE_LIST_ATTRIBUTES) {
            name = variable(svc.getGetNamedVariableListAttributes(), false);
        } else if (service == Service.DEFINE_NAMED_VARIABLE_LIST) {
            DefineNamedVariableListRequest define = svc.getDefineNamedVariableList();
            name = variable(define.getVariableListName(), false);
            listName = namedObject(define.getVariableListName());
            members = defs(define.getListOfVariable());
        } else if (service == Service.DELETE_NAMED_VARIABLE_LIST) {
            delete = deleteQuery(svc.getDeleteNamedVariableList());
        } else if (service == Service.GET_NAME_LIST) {
            nameList = nameListQuery(svc.getGetNameList());
        }
        return new ConfirmedRequest(
                invokeId, service, members, false, 0, List.of(), List.of(), name, nameList,
                listName, delete);
    }

    private static NameListQuery nameListQuery(GetNameListRequest req) {
        long objectClass =
                req.getObjectClass() != null && req.getObjectClass().getBasicObjectClass() != null
                        ? smallNonNegative(req.getObjectClass().getBasicObjectClass())
                        : -1;
        String continueAfter =
                req.getContinueAfter() != null ? identifier(req.getContinueAfter()) : null;
        GetNameListRequest.ObjectScope scope = req.getObjectScope();
        if (scope == null) {
            return new NameListQuery(objectClass, Scope.UNKNOWN, null, continueAfter);
        }
        if (scope.getDomainSpecific() != null) {
            return new NameListQuery(
                    objectClass,
                    Scope.DOMAIN,
                    identifier(scope.getDomainSpecific()),
                    continueAfter);
        }
        if (scope.getVmdSpecific() != null) {
            return new NameListQuery(objectClass, Scope.VMD, null, continueAfter);
        }
        if (scope.getAaSpecific() != null) {
            return new NameListQuery(objectClass, Scope.AA, null, continueAfter);
        }
        return new NameListQuery(objectClass, Scope.UNKNOWN, null, continueAfter);
    }

    private static DeleteQuery deleteQuery(DeleteNamedVariableListRequest req) {
        long scope =
                req.getScopeOfDelete() != null
                        ? smallNonNegative(req.getScopeOfDelete())
                        : DELETE_SCOPE_SPECIFIC;
        List<NamedObject> names = new ArrayList<>();
        if (req.getListOfVariableListName() != null) {
            for (ObjectName name : req.getListOfVariableListName().getObjectName()) {
                names.add(namedObject(name));
            }
        }
        boolean domainName = req.getDomainName() != null;
        if (domainName && req.getDomainName().getBasic() != null) {
            identifier(req.getDomainName().getBasic()); // validated only
        }
        return new DeleteQuery(scope, names, domainName);
    }

    private static Variable variable(ObjectName name, boolean alternateAccess) {
        NamedObject named = namedObject(name);
        if (named.scope() == Scope.DOMAIN) {
            return new Variable(named.domainId(), named.itemId(), alternateAccess);
        }
        return new Variable(null, null, alternateAccess);
    }

    /** Converts an ObjectName, validating every Identifier in it. */
    private static NamedObject namedObject(ObjectName name) {
        if (name == null) {
            return new NamedObject(Scope.UNKNOWN, null, null);
        }
        if (name.getDomainSpecific() != null) {
            ObjectName.DomainSpecific ds = name.getDomainSpecific();
            if (ds.getDomainID() == null || ds.getItemID() == null) {
                throw new MalformedException("incomplete domain-specific name");
            }
            return new NamedObject(
                    Scope.DOMAIN, identifier(ds.getDomainID()), identifier(ds.getItemID()));
        }
        if (name.getVmdSpecific() != null) {
            return new NamedObject(Scope.VMD, null, identifier(name.getVmdSpecific()));
        }
        if (name.getAaSpecific() != null) {
            return new NamedObject(Scope.AA, null, identifier(name.getAaSpecific()));
        }
        return new NamedObject(Scope.UNKNOWN, null, null);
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

    /** An enumeration-like INTEGER as a number in {@code 0..2^31-1}, else {@code -1}. */
    private static long smallNonNegative(BerInteger value) {
        if (value == null || value.value == null) {
            return -1;
        }
        BigInteger v = value.value;
        return v.signum() < 0 || v.bitLength() > 31 ? -1 : v.longValue();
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
                invokeId,
                Service.READ,
                variables(spec),
                spec != null && spec.getVariableListName() != null,
                0,
                List.of(),
                List.of(),
                null,
                null,
                null,
                null);
    }

    private static Pdu writeRequest(long invokeId, WriteRequest write) {
        VariableAccessSpecification spec = write.getVariableAccessSpecification();
        List<OptionalDouble> values = new ArrayList<>();
        List<Optional<String>> strings = new ArrayList<>();
        if (write.getListOfData() != null) {
            for (Data d : write.getListOfData().getData()) {
                values.add(firstStructureMember(d));
                strings.add(visibleString(d));
            }
        }
        return new ConfirmedRequest(
                invokeId,
                Service.WRITE,
                variables(spec),
                spec != null && spec.getVariableListName() != null,
                values.size(),
                values,
                strings,
                null,
                null,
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
            out.add(variable(name, alt));
        }
        return out;
    }

    /** The octets of a Data {@code visible-string} as ISO-8859-1 (byte-preserving), else empty. */
    private static Optional<String> visibleString(Data data) {
        if (data == null || data.getVisibleString() == null) {
            return Optional.empty();
        }
        return Optional.of(new String(data.getVisibleString().value, StandardCharsets.ISO_8859_1));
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
     * The invokeID field of something that looks like a confirmed PDU ({@code outerTag len 02 len
     * value ...}; Confirmed-Error uses {@code [0] IMPLICIT}, tag {@code 80}). Used to answer
     * requests the generated codec cannot decode and to correlate upstream responses without
     * decoding them.
     *
     * @param present the PDU has the outer tag and an invokeID TLV header
     * @param value the invokeID if it is a canonical Unsigned32
     * @param end offset just behind the invokeID TLV (valid only if {@code present})
     */
    private record RawInvokeId(boolean present, OptionalLong value, int end) {
        static final RawInvokeId ABSENT = new RawInvokeId(false, OptionalLong.empty(), -1);
    }

    private static RawInvokeId rawInvokeId(byte[] b, int outerTag) {
        try {
            if (b.length < 4 || (b[0] & 0xFF) != outerTag) {
                return RawInvokeId.ABSENT;
            }
            int i = 1;
            int lenOctets = 1;
            if ((b[i] & 0x80) != 0) {
                lenOctets = 1 + (b[i] & 0x7F);
            }
            i += lenOctets;
            // invokeID: universal INTEGER in requests/responses, [0] IMPLICIT in Confirmed-Error
            int invokeTag = outerTag == TAG_CONFIRMED_ERROR ? 0x80 : 0x02;
            return field(b, i, invokeTag);
        } catch (RuntimeException e) {
            return RawInvokeId.ABSENT;
        }
    }

    /** An Unsigned32 TLV with the given one-octet tag at {@code at}. */
    private static RawInvokeId field(byte[] b, int at, int tag) {
        if (at + 1 >= b.length || (b[at] & 0xFF) != tag) {
            return RawInvokeId.ABSENT;
        }
        int n = b[at + 1] & 0xFF;
        if (n > 0x7F || at + 2 + n > b.length) {
            return new RawInvokeId(true, OptionalLong.empty(), -1);
        }
        return new RawInvokeId(true, canonicalUnsigned32(b, at + 2, n), at + 2 + n);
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

    // --- Upstream PDUs ---

    /**
     * Classifies an upstream PDU without decoding it: Confirmed-Response ({@code A1}) with its
     * invokeID and service tag, Confirmed-Error ({@code A2}) with its invokeID, Reject ({@code A4})
     * with its originalInvokeID, everything else as {@code OTHER}.
     */
    public static UpstreamHeader peekUpstream(byte[] bytes) {
        if (bytes.length > 0) {
            int tag = bytes[0] & 0xFF;
            if (tag == TAG_CONFIRMED_RESPONSE) {
                RawInvokeId id = rawInvokeId(bytes, tag);
                OptionalInt service =
                        id.value().isPresent()
                                ? contextTagNumber(bytes, id.end())
                                : OptionalInt.empty();
                return new UpstreamHeader(UpstreamKind.CONFIRMED_RESPONSE, id.value(), service);
            }
            if (tag == TAG_CONFIRMED_ERROR) {
                return new UpstreamHeader(
                        UpstreamKind.CONFIRMED_ERROR,
                        rawInvokeId(bytes, tag).value(),
                        OptionalInt.empty());
            }
            if (tag == TAG_REJECT) {
                return new UpstreamHeader(
                        UpstreamKind.REJECT, rejectInvokeId(bytes), OptionalInt.empty());
            }
        }
        return new UpstreamHeader(UpstreamKind.OTHER, OptionalLong.empty(), OptionalInt.empty());
    }

    /** originalInvokeID ({@code [0] IMPLICIT Unsigned32}, optional) of a Reject PDU. */
    private static OptionalLong rejectInvokeId(byte[] b) {
        try {
            if (b.length < 2) {
                return OptionalLong.empty();
            }
            int i = 1 + ((b[1] & 0x80) != 0 ? 1 + (b[1] & 0x7F) : 1);
            return field(b, i, 0x80).value();
        } catch (RuntimeException e) {
            return OptionalLong.empty();
        }
    }

    /** Tag number of a context-specific tag at {@code at} (short or long form). */
    private static OptionalInt contextTagNumber(byte[] b, int at) {
        if (at < 0 || at >= b.length || (b[at] & 0xC0) != 0x80) {
            return OptionalInt.empty();
        }
        int number = b[at] & 0x1F;
        if (number != 0x1F) {
            return OptionalInt.of(number);
        }
        number = 0;
        for (int i = at + 1; i < b.length && i < at + 4; i++) {
            number = (number << 7) | (b[i] & 0x7F);
            if ((b[i] & 0x80) == 0) {
                return OptionalInt.of(number);
            }
        }
        return OptionalInt.empty();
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
        OptionalLong invokeId = unsigned32(pdu.getConfirmedResponsePDU().getInvokeID().value);
        if (invokeId.isEmpty()) {
            return Optional.empty();
        }
        List<String> names = new ArrayList<>();
        if (response.getListOfIdentifier() != null) {
            for (Identifier id : response.getListOfIdentifier().getIdentifier()) {
                // Kept as received; names with characters outside the Identifier set are hidden
                // by MmsReadPolicy (MmsReferenceMapper does not parse them).
                names.add(new String(id.value, StandardCharsets.ISO_8859_1));
            }
        }
        // moreFollows is "BOOLEAN DEFAULT TRUE" (ISO 9506-2): absent means more follow.
        boolean more = response.getMoreFollows() == null || response.getMoreFollows().value;
        return Optional.of(new NameListResponse(invokeId.getAsLong(), names, more));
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
        try {
            return Optional.of(defs(response.getListOfVariable()));
        } catch (MalformedException e) {
            return Optional.empty(); // member name outside the Identifier character set
        }
    }

    private static MMSpdu decodeStrict(byte[] bytes) {
        MMSpdu pdu = new MMSpdu();
        try {
            ByteArrayInputStream in = new ByteArrayInputStream(bytes);
            pdu.decode(in, null);
            if (in.available() != 0 || !sameExceptBooleanTrue(bytes, encodeToBytes(pdu))) {
                return null;
            }
            return pdu;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * A copy of a GetNameList request PDU with {@code continueAfter} set, or empty if {@code
     * requestPdu} is not a GetNameList request. {@code continueAfter} is a name as returned by
     * {@link #decodeNameListResponse} (ISO-8859-1, one char per octet) and is encoded the same way,
     * so the continuation carries exactly the octets the IED sent.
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
                .setContinueAfter(
                        new Identifier(continueAfter.getBytes(StandardCharsets.ISO_8859_1)));
        return Optional.of(encodeUnchecked(pdu));
    }

    /**
     * A Read request for the given domain-specific variables (no alternate access, no
     * specificationWithResult) with the given invokeID. Used by the proxy for its own checks (the
     * current {@code DatSet} of a report control block).
     */
    public static byte[] readRequest(long invokeId, List<Variable> variables) {
        VariableDefs list = new VariableDefs();
        for (Variable v : variables) {
            ObjectName.DomainSpecific ds = new ObjectName.DomainSpecific();
            ds.setDomainID(new Identifier(v.domainId().getBytes(StandardCharsets.ISO_8859_1)));
            ds.setItemID(new Identifier(v.itemId().getBytes(StandardCharsets.ISO_8859_1)));
            ObjectName name = new ObjectName();
            name.setDomainSpecific(ds);
            VariableSpecification spec = new VariableSpecification();
            spec.setName(name);
            VariableDefs.SEQUENCE def = new VariableDefs.SEQUENCE();
            def.setVariableSpecification(spec);
            list.getSEQUENCE().add(def);
        }
        VariableAccessSpecification access = new VariableAccessSpecification();
        access.setListOfVariable(list);
        ReadRequest read = new ReadRequest();
        read.setVariableAccessSpecification(access);
        ConfirmedServiceRequest service = new ConfirmedServiceRequest();
        service.setRead(read);
        ConfirmedRequestPDU request = new ConfirmedRequestPDU();
        request.setInvokeID(new Unsigned32(invokeId));
        request.setService(service);
        MMSpdu pdu = new MMSpdu();
        pdu.setConfirmedRequestPDU(request);
        return encodeUnchecked(pdu);
    }

    /**
     * The results of a Read response as VisibleStrings: per access result its octets (ISO-8859-1)
     * if it is a success of type {@code visible-string}, else empty (failure or other type). Empty
     * as a whole if {@code bytes} is not exactly one strictly decoded Read response, if it names a
     * variable list, or if its invokeID is not {@code invokeId}.
     */
    public static Optional<List<Optional<String>>> decodeReadStrings(byte[] bytes, long invokeId) {
        MMSpdu pdu = decodeStrict(bytes);
        if (pdu == null
                || pdu.getConfirmedResponsePDU() == null
                || pdu.getConfirmedResponsePDU().getInvokeID() == null
                || pdu.getConfirmedResponsePDU().getService() == null
                || pdu.getConfirmedResponsePDU().getService().getRead() == null) {
            return Optional.empty();
        }
        OptionalLong id = unsigned32(pdu.getConfirmedResponsePDU().getInvokeID().value);
        ReadResponse read = pdu.getConfirmedResponsePDU().getService().getRead();
        if (id.isEmpty()
                || id.getAsLong() != invokeId
                || read.getVariableAccessSpecification() != null
                || read.getListOfAccessResult() == null) {
            return Optional.empty();
        }
        List<Optional<String>> out = new ArrayList<>();
        for (AccessResult result : read.getListOfAccessResult().getAccessResult()) {
            out.add(
                    result.getSuccess() != null
                            ? visibleString(result.getSuccess())
                            : Optional.empty());
        }
        return Optional.of(out);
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

    /**
     * GetNameList-Response with the given names, encoded one octet per char (ISO-8859-1) like
     * {@link #decodeNameListResponse} decodes them.
     */
    public static byte[] nameListResponse(long invokeId, List<String> names, boolean moreFollows) {
        GetNameListResponse.ListOfIdentifier list = new GetNameListResponse.ListOfIdentifier();
        for (String name : names) {
            list.getIdentifier().add(new Identifier(name.getBytes(StandardCharsets.ISO_8859_1)));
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
