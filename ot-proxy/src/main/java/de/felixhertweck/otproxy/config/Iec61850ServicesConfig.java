package de.felixhertweck.otproxy.config;

import java.util.List;

/**
 * Optional {@code rules.iec61850_services} block: which MMS services beyond reads and controls the
 * IEC 61850 proxy lets through. Everything defaults to the restrictive choice.
 */
public class Iec61850ServicesConfig {

    private boolean allowReports = false;
    private boolean allowDynamicDatasets = false;
    private boolean allowFiles = false;
    private List<String> readableFcs = null;

    /**
     * Allow writes to report control block attributes (FC {@code BR}/{@code RP}), i.e. let clients
     * enable reporting. Writes in Logical Nodes hidden by the read policy stay denied.
     */
    public boolean isAllowReports() {
        return allowReports;
    }

    public void setAllowReports(boolean allowReports) {
        this.allowReports = allowReports;
    }

    /** Allow DefineNamedVariableList / DeleteNamedVariableList. */
    public boolean isAllowDynamicDatasets() {
        return allowDynamicDatasets;
    }

    public void setAllowDynamicDatasets(boolean allowDynamicDatasets) {
        this.allowDynamicDatasets = allowDynamicDatasets;
    }

    /** Allow FileOpen/FileRead/FileClose/FileDirectory (FileDelete is always denied). */
    public boolean isAllowFiles() {
        return allowFiles;
    }

    public void setAllowFiles(boolean allowFiles) {
        this.allowFiles = allowFiles;
    }

    /**
     * Functional constraints that may be read (e.g. {@code [ST, MX]}); {@code null} or empty means
     * all. FC {@code CO} is not affected: control items are governed by the control rules.
     */
    public List<String> getReadableFcs() {
        return readableFcs;
    }

    public void setReadableFcs(List<String> readableFcs) {
        this.readableFcs = readableFcs;
    }
}
