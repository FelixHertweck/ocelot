package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsReferenceMapper.MmsReference;
import org.junit.jupiter.api.Test;

class MmsReferenceMapperTest {

    @Test
    void parsesDataAttributePath() {
        MmsReference ref =
                MmsReferenceMapper.fromMms("RelayIEDPROT", "XCBR1$CO$Pos$Oper$ctlVal")
                        .orElseThrow();
        assertThat(ref.ln()).isEqualTo("XCBR1");
        assertThat(ref.fc()).isEqualTo("CO");
        assertThat(ref.path()).containsExactly("Pos", "Oper", "ctlVal");
        assertThat(ref.iecReference()).isEqualTo("RelayIEDPROT/XCBR1.Pos.Oper.ctlVal");
        assertThat(ref.dataObjectKey()).contains("RelayIEDPROT/XCBR1.Pos");
        assertThat(ref.itemId()).isEqualTo("XCBR1$CO$Pos$Oper$ctlVal");
    }

    @Test
    void parsesShortForms() {
        MmsReference ln = MmsReferenceMapper.fromMms("LD", "LLN0").orElseThrow();
        assertThat(ln.fc()).isNull();
        assertThat(ln.dataObjectKey()).isEmpty();
        assertThat(ln.iecReference()).isEqualTo("LD/LLN0");

        MmsReference fc = MmsReferenceMapper.fromMms("LD", "XCBR1$CO").orElseThrow();
        assertThat(fc.fc()).isEqualTo("CO");
        assertThat(fc.path()).isEmpty();
        assertThat(fc.dataObjectKey()).isEmpty();
    }

    @Test
    void rejectsMalformedNames() {
        assertThat(MmsReferenceMapper.fromMms(null, "A$B$C")).isEmpty();
        assertThat(MmsReferenceMapper.fromMms("", "A$B$C")).isEmpty();
        assertThat(MmsReferenceMapper.fromMms("LD", "")).isEmpty();
        assertThat(MmsReferenceMapper.fromMms("LD", "A$$C")).isEmpty();
        assertThat(MmsReferenceMapper.fromMms("LD", "A$B$")).isEmpty();
        assertThat(MmsReferenceMapper.fromMms("LD", "$B$C")).isEmpty();
    }

    @Test
    void roundTripsIecReference() {
        MmsReference ref =
                MmsReferenceMapper.fromIec("RelayIEDPROT/MMXU1.TotW.mag.f", "MX").orElseThrow();
        assertThat(ref.domainId()).isEqualTo("RelayIEDPROT");
        assertThat(ref.itemId()).isEqualTo("MMXU1$MX$TotW$mag$f");
        assertThat(ref.path()).isEqualTo(List.of("TotW", "mag", "f"));
        assertThat(MmsReferenceMapper.fromMms(ref.domainId(), ref.itemId())).contains(ref);
        assertThat(ref.dataObjectKey()).contains("RelayIEDPROT/MMXU1.TotW");
    }

    @Test
    void rejectsMalformedIecReferences() {
        assertThat(MmsReferenceMapper.fromIec("noSlash", "ST")).isEmpty();
        assertThat(MmsReferenceMapper.fromIec("LD/LN..DO", "ST")).isEmpty();
        assertThat(MmsReferenceMapper.fromIec("LD/LN.DO", null)).isEmpty();
    }
}
