package de.felixhertweck.otproxy.core.model;

import java.time.Instant;

/**
 * A protocol-neutral write/control request. {@code target} is the canonical rule key: a Modbus
 * register address (as a String) or an IEC 61850 object reference (e.g. {@code
 * RelayIEDPROT/XCBR1.Pos}). {@code value} is the written value; a boolean IEC control value is
 * carried as {@code 1}/{@code 0}. The value is a {@code double}: it represents every Modbus 16-bit
 * value and IEC 61850 boolean/integer/unsigned/float control values exactly (integers beyond 2^53
 * lose precision, which is irrelevant for the configured ranges). {@code NaN} marks requests that
 * carry no value (e.g. an IEC 61850 Select or Cancel).
 */
public record WriteRequest(
        String protocol, String target, double value, String sourceIp, Instant timestamp) {}
