package de.felixhertweck.simulator.service;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import de.felixhertweck.simulator.model.Iec61850References;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class IcdFileLoader {

    private static final Logger logger = LoggerFactory.getLogger(IcdFileLoader.class);

    /** IED name as written in the bundled relay.icd. */
    static final String BUNDLED_IED_NAME = "SIP1";

    /**
     * Extracts the relay.icd SCL file from the classpath to a temporary file, renamed to the
     * configured IED name ({@link Iec61850References#IED_NAME}).
     *
     * @return The absolute path to the temporary file.
     * @throws IOException If the extraction fails.
     */
    public String extractToTemp() throws IOException {
        return extractToTemp(Iec61850References.IED_NAME);
    }

    /**
     * Extracts the relay.icd SCL file from the classpath to a temporary file, with the IED name
     * replaced by {@code iedName}.
     *
     * @param iedName IED name to write into the SCL file.
     * @return The absolute path to the temporary file.
     * @throws IOException If the extraction fails.
     */
    public String extractToTemp(String iedName) throws IOException {
        try (InputStream is = getClass().getResourceAsStream("/relay.icd")) {
            if (is == null) {
                throw new IOException("Could not find relay.icd in classpath");
            }
            File tempFile = File.createTempFile("relay", ".icd");
            tempFile.deleteOnExit();

            String scl = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            scl =
                    scl.replace(
                                    "<IED name=\"" + BUNDLED_IED_NAME + "\"",
                                    "<IED name=\"" + iedName + "\"")
                            .replace(
                                    "iedName=\"" + BUNDLED_IED_NAME + "\"",
                                    "iedName=\"" + iedName + "\"");
            Files.writeString(tempFile.toPath(), scl, StandardCharsets.UTF_8);

            logger.info(
                    "Extracted SCL/ICD file to {} (IED name {})",
                    tempFile.getAbsolutePath(),
                    iedName);
            return tempFile.getAbsolutePath();
        }
    }
}
