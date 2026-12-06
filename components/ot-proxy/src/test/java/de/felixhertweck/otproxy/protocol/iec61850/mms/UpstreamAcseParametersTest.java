package de.felixhertweck.otproxy.protocol.iec61850.mms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.beanit.josistack.ClientAcseSap;
import de.felixhertweck.otproxy.config.UpstreamConfig;
import org.junit.jupiter.api.Test;

class UpstreamAcseParametersTest {

    @Test
    void defaultConfigKeepsTheFormerHardCodedTransportSelectors() {
        ClientAcseSap sap = new ClientAcseSap();
        UpstreamAcseParameters.from(new UpstreamConfig()).applyTo(sap);
        assertThat(sap.tSap.tSelLocal).containsExactly(0, 0);
        assertThat(sap.tSap.tSelRemote).containsExactly(0, 1);
        // untouched library defaults
        assertThat(sap.pSelRemote).containsExactly(0, 0, 0, 1);
        assertThat(sap.sSelRemote).containsExactly(0, 1);
    }

    @Test
    void configuredValuesAreApplied() {
        UpstreamConfig c = new UpstreamConfig();
        c.setTselRemote("0A0B");
        c.setPselRemote("000000FF");
        c.setSselRemote("0102");
        c.setApTitleCalled("1.2.3");
        c.setAeQualifierCalled(5);
        ClientAcseSap sap = new ClientAcseSap();
        UpstreamAcseParameters.from(c).applyTo(sap);
        assertThat(sap.tSap.tSelRemote).containsExactly(0x0A, 0x0B);
        assertThat(sap.pSelRemote).containsExactly(0, 0, 0, (byte) 0xFF);
        assertThat(sap.sSelRemote).containsExactly(1, 2);
    }

    @Test
    void malformedValuesFailAtStartup() {
        UpstreamConfig badHex = new UpstreamConfig();
        badHex.setPselRemote("xyz");
        assertThatThrownBy(() -> UpstreamAcseParameters.from(badHex))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("psel_remote");
        UpstreamConfig badOid = new UpstreamConfig();
        badOid.setApTitleCalled("1.a.3");
        assertThatThrownBy(() -> UpstreamAcseParameters.from(badOid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ap_title_called");
    }
}
