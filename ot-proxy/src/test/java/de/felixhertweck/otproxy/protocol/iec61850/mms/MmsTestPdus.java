package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import com.beanit.asn1bean.ber.ReverseByteArrayOutputStream;
import com.beanit.asn1bean.ber.types.BerBitString;
import com.beanit.asn1bean.ber.types.BerInteger;
import com.beanit.asn1bean.ber.types.BerNull;
import com.beanit.asn1bean.ber.types.string.BerGraphicString;
import com.beanit.asn1bean.ber.types.string.BerVisibleString;
import com.beanit.iec61850bean.internal.BerBoolean;
import com.beanit.iec61850bean.internal.mms.asn1.AccessResult;
import com.beanit.iec61850bean.internal.mms.asn1.AlternateAccess;
import com.beanit.iec61850bean.internal.mms.asn1.AlternateAccessSelection;
import com.beanit.iec61850bean.internal.mms.asn1.ConcludeRequestPDU;
import com.beanit.iec61850bean.internal.mms.asn1.ConfirmedRequestPDU;
import com.beanit.iec61850bean.internal.mms.asn1.ConfirmedResponsePDU;
import com.beanit.iec61850bean.internal.mms.asn1.ConfirmedServiceRequest;
import com.beanit.iec61850bean.internal.mms.asn1.ConfirmedServiceResponse;
import com.beanit.iec61850bean.internal.mms.asn1.Data;
import com.beanit.iec61850bean.internal.mms.asn1.DataAccessError;
import com.beanit.iec61850bean.internal.mms.asn1.DefineNamedVariableListRequest;
import com.beanit.iec61850bean.internal.mms.asn1.DeleteNamedVariableListRequest;
import com.beanit.iec61850bean.internal.mms.asn1.FileCloseRequest;
import com.beanit.iec61850bean.internal.mms.asn1.FileDeleteRequest;
import com.beanit.iec61850bean.internal.mms.asn1.FileDirectoryRequest;
import com.beanit.iec61850bean.internal.mms.asn1.FileName;
import com.beanit.iec61850bean.internal.mms.asn1.FileOpenRequest;
import com.beanit.iec61850bean.internal.mms.asn1.FileReadRequest;
import com.beanit.iec61850bean.internal.mms.asn1.FloatingPoint;
import com.beanit.iec61850bean.internal.mms.asn1.GetNameListRequest;
import com.beanit.iec61850bean.internal.mms.asn1.GetNameListResponse;
import com.beanit.iec61850bean.internal.mms.asn1.GetNamedVariableListAttributesRequest;
import com.beanit.iec61850bean.internal.mms.asn1.GetNamedVariableListAttributesResponse;
import com.beanit.iec61850bean.internal.mms.asn1.GetVariableAccessAttributesRequest;
import com.beanit.iec61850bean.internal.mms.asn1.Identifier;
import com.beanit.iec61850bean.internal.mms.asn1.MMSpdu;
import com.beanit.iec61850bean.internal.mms.asn1.ObjectClass;
import com.beanit.iec61850bean.internal.mms.asn1.ObjectName;
import com.beanit.iec61850bean.internal.mms.asn1.ReadRequest;
import com.beanit.iec61850bean.internal.mms.asn1.ReadResponse;
import com.beanit.iec61850bean.internal.mms.asn1.RejectPDU;
import com.beanit.iec61850bean.internal.mms.asn1.Unsigned32;
import com.beanit.iec61850bean.internal.mms.asn1.VariableAccessSpecification;
import com.beanit.iec61850bean.internal.mms.asn1.VariableDefs;
import com.beanit.iec61850bean.internal.mms.asn1.VariableSpecification;
import com.beanit.iec61850bean.internal.mms.asn1.WriteRequest;

/** Builds MMS request PDUs from the generated ASN.1 classes (test code only). */
final class MmsTestPdus {

    static final String LD = "RelayIEDPROT";

    private MmsTestPdus() {}

    // --- Variables ---

    static VariableDefs.SEQUENCE var(String domain, String item) {
        ObjectName.DomainSpecific ds = new ObjectName.DomainSpecific();
        ds.setDomainID(new Identifier(domain.getBytes(StandardCharsets.UTF_8)));
        ds.setItemID(new Identifier(item.getBytes(StandardCharsets.UTF_8)));
        ObjectName name = new ObjectName();
        name.setDomainSpecific(ds);
        return seq(name, false);
    }

    static VariableDefs.SEQUENCE var(String item) {
        return var(LD, item);
    }

    static VariableDefs.SEQUENCE varWithAlternateAccess(String item) {
        VariableDefs.SEQUENCE seq = var(item);
        AlternateAccessSelection selection = new AlternateAccessSelection();
        AlternateAccessSelection.SelectAccess access = new AlternateAccessSelection.SelectAccess();
        access.setAllElements(new BerNull());
        selection.setSelectAccess(access);
        AlternateAccess.CHOICE choice = new AlternateAccess.CHOICE();
        choice.setUnnamed(selection);
        AlternateAccess alternate = new AlternateAccess();
        alternate.getCHOICE().add(choice);
        seq.setAlternateAccess(alternate);
        return seq;
    }

    static VariableDefs.SEQUENCE vmdSpecificVar(String item) {
        ObjectName name = new ObjectName();
        name.setVmdSpecific(new Identifier(item.getBytes(StandardCharsets.UTF_8)));
        return seq(name, false);
    }

    private static VariableDefs.SEQUENCE seq(ObjectName name, boolean unused) {
        VariableSpecification spec = new VariableSpecification();
        spec.setName(name);
        VariableDefs.SEQUENCE seq = new VariableDefs.SEQUENCE();
        seq.setVariableSpecification(spec);
        return seq;
    }

    private static VariableAccessSpecification listOfVariable(VariableDefs.SEQUENCE... vars) {
        VariableDefs defs = new VariableDefs();
        for (VariableDefs.SEQUENCE v : vars) {
            defs.getSEQUENCE().add(v);
        }
        VariableAccessSpecification spec = new VariableAccessSpecification();
        spec.setListOfVariable(defs);
        return spec;
    }

    private static VariableAccessSpecification namedList(String domain, String item) {
        ObjectName.DomainSpecific ds = new ObjectName.DomainSpecific();
        ds.setDomainID(new Identifier(domain.getBytes(StandardCharsets.UTF_8)));
        ds.setItemID(new Identifier(item.getBytes(StandardCharsets.UTF_8)));
        ObjectName name = new ObjectName();
        name.setDomainSpecific(ds);
        VariableAccessSpecification spec = new VariableAccessSpecification();
        spec.setVariableListName(name);
        return spec;
    }

    // --- Data ---

    static Data bool(boolean v) {
        Data d = new Data();
        d.setBool(new BerBoolean(v));
        return d;
    }

    static Data integer(long v) {
        Data d = new Data();
        d.setInteger(new BerInteger(v));
        return d;
    }

    static Data unsigned(long v) {
        Data d = new Data();
        d.setUnsigned(new BerInteger(v));
        return d;
    }

    static Data float32(float v) {
        int bits = Float.floatToIntBits(v);
        byte[] b = {
            8, (byte) (bits >>> 24), (byte) (bits >>> 16), (byte) (bits >>> 8), (byte) bits
        };
        Data d = new Data();
        d.setFloatingPoint(new FloatingPoint(b));
        return d;
    }

    static Data float64(double v) {
        long bits = Double.doubleToLongBits(v);
        byte[] b = new byte[9];
        b[0] = 11;
        for (int i = 0; i < 8; i++) {
            b[1 + i] = (byte) (bits >>> (56 - 8 * i));
        }
        Data d = new Data();
        d.setFloatingPoint(new FloatingPoint(b));
        return d;
    }

    /** A bit string whose first bit is {@code bits.charAt(0)}. */
    static Data bitString(String bits) {
        boolean[] b = new boolean[bits.length()];
        for (int i = 0; i < b.length; i++) {
            b[i] = bits.charAt(i) == '1';
        }
        Data d = new Data();
        d.setBitString(new BerBitString(b));
        return d;
    }

    static Data visibleString(String s) {
        Data d = new Data();
        d.setVisibleString(new BerVisibleString(s));
        return d;
    }

    /** Control structure as written by iec61850bean: ctlVal first, then filler members. */
    static Data control(Data ctlVal) {
        Data.Structure structure = new Data.Structure();
        structure.getData().add(ctlVal);
        structure.getData().add(integer(1));
        structure.getData().add(bool(false));
        Data d = new Data();
        d.setStructure(structure);
        return d;
    }

    // --- Requests ---

    static byte[] write(long invokeId, VariableDefs.SEQUENCE[] vars, Data... data) {
        WriteRequest write = new WriteRequest();
        write.setVariableAccessSpecification(listOfVariable(vars));
        WriteRequest.ListOfData list = new WriteRequest.ListOfData();
        for (Data d : data) {
            list.getData().add(d);
        }
        write.setListOfData(list);
        ConfirmedServiceRequest svc = new ConfirmedServiceRequest();
        svc.setWrite(write);
        return confirmed(invokeId, svc);
    }

    static byte[] write(long invokeId, String item, Data data) {
        return write(invokeId, new VariableDefs.SEQUENCE[] {var(item)}, data);
    }

    static byte[] writeNamedList(long invokeId, Data... data) {
        WriteRequest write = new WriteRequest();
        write.setVariableAccessSpecification(namedList(LD, "LLN0$DataSet1"));
        WriteRequest.ListOfData list = new WriteRequest.ListOfData();
        for (Data d : data) {
            list.getData().add(d);
        }
        write.setListOfData(list);
        ConfirmedServiceRequest svc = new ConfirmedServiceRequest();
        svc.setWrite(write);
        return confirmed(invokeId, svc);
    }

    static byte[] read(long invokeId, VariableDefs.SEQUENCE... vars) {
        ReadRequest read = new ReadRequest();
        read.setVariableAccessSpecification(listOfVariable(vars));
        ConfirmedServiceRequest svc = new ConfirmedServiceRequest();
        svc.setRead(read);
        return confirmed(invokeId, svc);
    }

    static byte[] read(long invokeId, String item) {
        return read(invokeId, var(item));
    }

    static byte[] readNamedList(long invokeId) {
        ReadRequest read = new ReadRequest();
        read.setSpecificationWithResult(new BerBoolean(true));
        read.setVariableAccessSpecification(namedList(LD, "LLN0$DataSet1"));
        ConfirmedServiceRequest svc = new ConfirmedServiceRequest();
        svc.setRead(read);
        return confirmed(invokeId, svc);
    }

    static byte[] getNameList(long invokeId) {
        GetNameListRequest req = new GetNameListRequest();
        ObjectClass cls = new ObjectClass();
        cls.setBasicObjectClass(new BerInteger(9));
        req.setObjectClass(cls);
        GetNameListRequest.ObjectScope scope = new GetNameListRequest.ObjectScope();
        scope.setVmdSpecific(new BerNull());
        req.setObjectScope(scope);
        ConfirmedServiceRequest svc = new ConfirmedServiceRequest();
        svc.setGetNameList(req);
        return confirmed(invokeId, svc);
    }

    /** GetNameList for {@code objectClass}; {@code domain == null} means VMD scope. */
    static byte[] getNameList(
            long invokeId, long objectClass, String domain, String continueAfter) {
        GetNameListRequest req = new GetNameListRequest();
        ObjectClass cls = new ObjectClass();
        cls.setBasicObjectClass(new BerInteger(objectClass));
        req.setObjectClass(cls);
        GetNameListRequest.ObjectScope scope = new GetNameListRequest.ObjectScope();
        if (domain == null) {
            scope.setVmdSpecific(new BerNull());
        } else {
            scope.setDomainSpecific(new Identifier(domain.getBytes(StandardCharsets.UTF_8)));
        }
        req.setObjectScope(scope);
        if (continueAfter != null) {
            req.setContinueAfter(new Identifier(continueAfter.getBytes(StandardCharsets.UTF_8)));
        }
        ConfirmedServiceRequest svc = new ConfirmedServiceRequest();
        svc.setGetNameList(req);
        return confirmed(invokeId, svc);
    }

    static byte[] getVariableAccessAttributes(long invokeId, String domain, String item) {
        GetVariableAccessAttributesRequest req = new GetVariableAccessAttributesRequest();
        req.setName(objectName(domain, item));
        ConfirmedServiceRequest svc = new ConfirmedServiceRequest();
        svc.setGetVariableAccessAttributes(req);
        return confirmed(invokeId, svc);
    }

    static byte[] getNamedVariableListAttributes(long invokeId, String domain, String item) {
        GetNamedVariableListAttributesRequest req = new GetNamedVariableListAttributesRequest();
        req.setDomainSpecific(objectName(domain, item).getDomainSpecific());
        ConfirmedServiceRequest svc = new ConfirmedServiceRequest();
        svc.setGetNamedVariableListAttributes(req);
        return confirmed(invokeId, svc);
    }

    /** GetNamedVariableListAttributes response whose members are {@code LN$FC$DO} items of LD. */
    static byte[] dataSetAttributesResponse(long invokeId, String... items) {
        VariableDefs defs = new VariableDefs();
        for (String item : items) {
            defs.getSEQUENCE().add(var(item));
        }
        GetNamedVariableListAttributesResponse response =
                new GetNamedVariableListAttributesResponse();
        response.setMmsDeletable(new BerBoolean(false));
        response.setListOfVariable(defs);
        ConfirmedServiceResponse svc = new ConfirmedServiceResponse();
        svc.setGetNamedVariableListAttributes(response);
        return confirmedResponse(invokeId, svc);
    }

    static byte[] fileDirectory(long invokeId) {
        FileDirectoryRequest req = new FileDirectoryRequest();
        FileName name = new FileName();
        name.getBerGraphicString().add(new BerGraphicString("/".getBytes(StandardCharsets.UTF_8)));
        req.setFileSpecification(name);
        ConfirmedServiceRequest svc = new ConfirmedServiceRequest();
        svc.setFileDirectory(req);
        return confirmed(invokeId, svc);
    }

    static byte[] fileOpen(long invokeId) {
        FileOpenRequest req = new FileOpenRequest();
        FileName name = new FileName();
        name.getBerGraphicString()
                .add(new BerGraphicString("x.cid".getBytes(StandardCharsets.UTF_8)));
        req.setFileName(name);
        req.setInitialPosition(new Unsigned32(0));
        ConfirmedServiceRequest svc = new ConfirmedServiceRequest();
        svc.setFileOpen(req);
        return confirmed(invokeId, svc);
    }

    static byte[] fileRead(long invokeId) {
        ConfirmedServiceRequest svc = new ConfirmedServiceRequest();
        svc.setFileRead(new FileReadRequest(1));
        return confirmed(invokeId, svc);
    }

    static byte[] fileClose(long invokeId) {
        ConfirmedServiceRequest svc = new ConfirmedServiceRequest();
        svc.setFileClose(new FileCloseRequest(1));
        return confirmed(invokeId, svc);
    }

    /** Identify ({@code [2] NULL}) is not in the generated codec: hand-encoded. */
    static byte[] identify(long invokeId) {
        return new byte[] {(byte) 0xA0, 0x05, 0x02, 0x01, (byte) invokeId, (byte) 0x82, 0x00};
    }

    /** Status ({@code [0] BOOLEAN}) is not in the generated codec: hand-encoded. */
    static byte[] status(long invokeId) {
        return new byte[] {
            (byte) 0xA0, 0x06, 0x02, 0x01, (byte) invokeId, (byte) 0x80, 0x01, (byte) 0xFF
        };
    }

    private static ObjectName objectName(String domain, String item) {
        ObjectName.DomainSpecific ds = new ObjectName.DomainSpecific();
        ds.setDomainID(new Identifier(domain.getBytes(StandardCharsets.UTF_8)));
        ds.setItemID(new Identifier(item.getBytes(StandardCharsets.UTF_8)));
        ObjectName name = new ObjectName();
        name.setDomainSpecific(ds);
        return name;
    }

    private static byte[] confirmedResponse(long invokeId, ConfirmedServiceResponse svc) {
        ConfirmedResponsePDU resp = new ConfirmedResponsePDU();
        resp.setInvokeID(new Unsigned32(invokeId));
        resp.setService(svc);
        MMSpdu pdu = new MMSpdu();
        pdu.setConfirmedResponsePDU(resp);
        return encode(pdu);
    }

    static byte[] defineNamedVariableList(long invokeId) {
        DefineNamedVariableListRequest req = new DefineNamedVariableListRequest();
        ObjectName.DomainSpecific ds = new ObjectName.DomainSpecific();
        ds.setDomainID(new Identifier(LD.getBytes(StandardCharsets.UTF_8)));
        ds.setItemID(new Identifier("LLN0$New".getBytes(StandardCharsets.UTF_8)));
        ObjectName name = new ObjectName();
        name.setDomainSpecific(ds);
        req.setVariableListName(name);
        VariableDefs defs = new VariableDefs();
        defs.getSEQUENCE().add(var("MMXU1$MX$TotW"));
        req.setListOfVariable(defs);
        ConfirmedServiceRequest svc = new ConfirmedServiceRequest();
        svc.setDefineNamedVariableList(req);
        return confirmed(invokeId, svc);
    }

    /** DefineNamedVariableList of {@code listName} with {@code LN$FC$DO} members of LD. */
    static byte[] defineNamedVariableList(
            long invokeId, ObjectName listName, String... memberItems) {
        DefineNamedVariableListRequest req = new DefineNamedVariableListRequest();
        req.setVariableListName(listName);
        VariableDefs defs = new VariableDefs();
        for (String item : memberItems) {
            defs.getSEQUENCE().add(var(item));
        }
        req.setListOfVariable(defs);
        ConfirmedServiceRequest svc = new ConfirmedServiceRequest();
        svc.setDefineNamedVariableList(req);
        return confirmed(invokeId, svc);
    }

    /** Deletes the domain-specific data set {@code LD/LLN0$New} (scope specific). */
    static byte[] deleteNamedVariableList(long invokeId) {
        return deleteNamedVariableList(invokeId, 0L, domainName(LD, "LLN0$New"));
    }

    /** DeleteNamedVariableList; {@code scope == null} leaves scopeOfDelete at its default. */
    static byte[] deleteNamedVariableList(long invokeId, Long scope, ObjectName... names) {
        DeleteNamedVariableListRequest req = new DeleteNamedVariableListRequest();
        if (scope != null) {
            req.setScopeOfDelete(new BerInteger(scope));
        }
        if (names.length > 0) {
            DeleteNamedVariableListRequest.ListOfVariableListName list =
                    new DeleteNamedVariableListRequest.ListOfVariableListName();
            for (ObjectName name : names) {
                list.getObjectName().add(name);
            }
            req.setListOfVariableListName(list);
        }
        ConfirmedServiceRequest svc = new ConfirmedServiceRequest();
        svc.setDeleteNamedVariableList(req);
        return confirmed(invokeId, svc);
    }

    static ObjectName domainName(String domain, String item) {
        return objectName(domain, item);
    }

    static ObjectName aaName(String item) {
        ObjectName name = new ObjectName();
        name.setAaSpecific(new Identifier(item.getBytes(StandardCharsets.UTF_8)));
        return name;
    }

    static ObjectName vmdName(String item) {
        ObjectName name = new ObjectName();
        name.setVmdSpecific(new Identifier(item.getBytes(StandardCharsets.UTF_8)));
        return name;
    }

    /** GetNameList response; {@code moreFollows == null} omits the field (DEFAULT TRUE). */
    static byte[] nameListResponse(long invokeId, Boolean moreFollows, String... names) {
        GetNameListResponse.ListOfIdentifier list = new GetNameListResponse.ListOfIdentifier();
        for (String name : names) {
            list.getIdentifier().add(new Identifier(name.getBytes(StandardCharsets.UTF_8)));
        }
        GetNameListResponse response = new GetNameListResponse();
        response.setListOfIdentifier(list);
        if (moreFollows != null) {
            response.setMoreFollows(new BerBoolean(moreFollows));
        }
        ConfirmedServiceResponse svc = new ConfirmedServiceResponse();
        svc.setGetNameList(response);
        return confirmedResponse(invokeId, svc);
    }

    /** Read-Response with one success item (an integer), as an IED would send it. */
    static byte[] readResponse(long invokeId) {
        AccessResult result = new AccessResult();
        result.setSuccess(integer(1));
        ReadResponse.ListOfAccessResult list = new ReadResponse.ListOfAccessResult();
        list.getAccessResult().add(result);
        ReadResponse response = new ReadResponse();
        response.setListOfAccessResult(list);
        ConfirmedServiceResponse svc = new ConfirmedServiceResponse();
        svc.setRead(response);
        return confirmedResponse(invokeId, svc);
    }

    /**
     * Read-Response with the given results; a {@code null} entry is a failure ({@code
     * object-non-existent}).
     */
    static byte[] readResponse(long invokeId, Data... results) {
        ReadResponse.ListOfAccessResult list = new ReadResponse.ListOfAccessResult();
        for (Data data : results) {
            AccessResult result = new AccessResult();
            if (data != null) {
                result.setSuccess(data);
            } else {
                result.setFailure(new DataAccessError(10));
            }
            list.getAccessResult().add(result);
        }
        ReadResponse response = new ReadResponse();
        response.setListOfAccessResult(list);
        ConfirmedServiceResponse svc = new ConfirmedServiceResponse();
        svc.setRead(response);
        return confirmedResponse(invokeId, svc);
    }

    /** Reject PDU from the IED for a confirmed request ({@code invalid-argument}). */
    static byte[] reject(long originalInvokeId) {
        RejectPDU.RejectReason reason = new RejectPDU.RejectReason();
        reason.setConfirmedRequestPDU(new BerInteger(4));
        RejectPDU reject = new RejectPDU();
        reject.setOriginalInvokeID(new Unsigned32(originalInvokeId));
        reject.setRejectReason(reason);
        MMSpdu pdu = new MMSpdu();
        pdu.setRejectPDU(reject);
        return encode(pdu);
    }

    /**
     * Replaces the content octet of the first {@code tag 01 01} BOOLEAN TRUE (re-encoded form) with
     * {@code value}, as a DER encoder (0xFF) or another BER encoder would send it.
     */
    static byte[] withBooleanTrueAs(byte[] pdu, int tag, int value) {
        byte[] out = pdu.clone();
        for (int i = 0; i + 2 < out.length; i++) {
            if ((out[i] & 0xFF) == tag && out[i + 1] == 1 && out[i + 2] == 1) {
                out[i + 2] = (byte) value;
                return out;
            }
        }
        throw new IllegalArgumentException("no BOOLEAN TRUE with tag " + tag);
    }

    static byte[] fileDelete(long invokeId) {
        FileDeleteRequest req = new FileDeleteRequest();
        req.getBerGraphicString()
                .add(new BerGraphicString("x.cid".getBytes(StandardCharsets.UTF_8)));
        ConfirmedServiceRequest svc = new ConfirmedServiceRequest();
        svc.setFileDelete(req);
        return confirmed(invokeId, svc);
    }

    static byte[] conclude() {
        MMSpdu pdu = new MMSpdu();
        pdu.setConcludeRequestPDU(new ConcludeRequestPDU());
        return encode(pdu);
    }

    private static byte[] confirmed(long invokeId, ConfirmedServiceRequest svc) {
        ConfirmedRequestPDU req = new ConfirmedRequestPDU();
        req.setInvokeID(new Unsigned32(invokeId));
        req.setService(svc);
        MMSpdu pdu = new MMSpdu();
        pdu.setConfirmedRequestPDU(req);
        return encode(pdu);
    }

    static byte[] encode(MMSpdu pdu) {
        try {
            ReverseByteArrayOutputStream out = new ReverseByteArrayOutputStream(1024, true);
            pdu.encode(out);
            return out.getArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static MMSpdu decode(byte[] bytes) {
        try {
            MMSpdu pdu = new MMSpdu();
            pdu.decode(new ByteArrayInputStream(bytes), null);
            return pdu;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
