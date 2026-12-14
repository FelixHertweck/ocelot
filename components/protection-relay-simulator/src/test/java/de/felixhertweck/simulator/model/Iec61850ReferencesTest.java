package de.felixhertweck.simulator.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class Iec61850ReferencesTest {

    @Test
    void resolveIedNameFallsBackToDefault() {
        assertEquals(Iec61850References.DEFAULT_IED_NAME, Iec61850References.resolveIedName(null));
        assertEquals(Iec61850References.DEFAULT_IED_NAME, Iec61850References.resolveIedName(" "));
    }

    @Test
    void resolveIedNameAcceptsValidName() {
        assertEquals("SIP2", Iec61850References.resolveIedName(" SIP2 "));
    }

    @Test
    void resolveIedNameRejectsInvalidName() {
        assertThrows(
                IllegalArgumentException.class, () -> Iec61850References.resolveIedName("2SIP"));
        assertThrows(
                IllegalArgumentException.class, () -> Iec61850References.resolveIedName("SIP/1"));
    }
}
