package de.felixhertweck.simulator.service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class IcdFileLoaderTest {

    @Test
    void extractToTempRenamesIed() throws Exception {
        String scl =
                Files.readString(
                        Path.of(new IcdFileLoader().extractToTemp("SIP2")), StandardCharsets.UTF_8);

        assertTrue(scl.contains("<IED name=\"SIP2\""), "IED element should carry the new name");
        assertTrue(scl.contains("iedName=\"SIP2\""), "ConnectedAP should carry the new name");
        assertFalse(scl.contains("\"SIP1\""), "No reference to the bundled name should remain");
    }
}
