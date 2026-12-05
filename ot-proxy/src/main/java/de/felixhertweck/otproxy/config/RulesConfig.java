package de.felixhertweck.otproxy.config;

import java.util.ArrayList;
import java.util.List;

public class RulesConfig {
    private DirectionalActionConfig defaultAction;
    private String defaultOnViolation;
    private DirectionalRateLimitConfig defaultRateLimit;
    private List<RegisterRuleConfig> registers = new ArrayList<>();
    private List<Iec61850PointRuleConfig> objects = new ArrayList<>();
    private Iec61850ServicesConfig iec61850Services = new Iec61850ServicesConfig();

    public DirectionalActionConfig getDefaultAction() {
        return defaultAction;
    }

    public void setDefaultAction(DirectionalActionConfig defaultAction) {
        this.defaultAction = defaultAction;
    }

    /** Fail-safe {@code DENY} when unset. */
    public String getDefaultWriteAction() {
        return defaultAction != null && defaultAction.getWrite() != null
                ? defaultAction.getWrite()
                : "DENY";
    }

    /** Fail-safe {@code DENY} when unset. */
    public String getDefaultReadAction() {
        return defaultAction != null && defaultAction.getRead() != null
                ? defaultAction.getRead()
                : "DENY";
    }

    /**
     * Fallback {@code on_violation} for registers (and rate limits) that do not specify their own.
     * {@code null} falls back to {@code MODBUS_EXCEPTION}.
     */
    public String getDefaultOnViolation() {
        return defaultOnViolation;
    }

    public void setDefaultOnViolation(String defaultOnViolation) {
        this.defaultOnViolation = defaultOnViolation;
    }

    /**
     * Read/write rate limits applied to a register that does not define its own. A register-level
     * {@code read}/{@code write} always takes precedence. {@code null} (or a null direction) means
     * that direction is unthrottled unless the register specifies it.
     */
    public DirectionalRateLimitConfig getDefaultRateLimit() {
        return defaultRateLimit;
    }

    public void setDefaultRateLimit(DirectionalRateLimitConfig defaultRateLimit) {
        this.defaultRateLimit = defaultRateLimit;
    }

    public List<RegisterRuleConfig> getRegisters() {
        return registers;
    }

    public void setRegisters(List<RegisterRuleConfig> registers) {
        this.registers = registers;
    }

    /** IEC 61850 object rules, keyed by object reference. */
    public List<Iec61850PointRuleConfig> getObjects() {
        return objects;
    }

    public void setObjects(List<Iec61850PointRuleConfig> objects) {
        this.objects = objects;
    }

    /** IEC 61850 service policy (reports, data sets, files, readable FCs). Never {@code null}. */
    public Iec61850ServicesConfig getIec61850Services() {
        return iec61850Services;
    }

    public void setIec61850Services(Iec61850ServicesConfig iec61850Services) {
        this.iec61850Services =
                iec61850Services != null ? iec61850Services : new Iec61850ServicesConfig();
    }
}
