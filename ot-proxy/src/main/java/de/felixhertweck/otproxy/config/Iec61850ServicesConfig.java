package de.felixhertweck.otproxy.config;

/**
 * Optional {@code rules.iec61850_services} block: plain on/off switches for the MMS services beyond
 * reads and controls. Everything defaults to off.
 */
public class Iec61850ServicesConfig {

    private boolean allowReports = false;
    private boolean allowDynamicDatasets = false;
    private boolean allowFiles = false;

    /**
     * Allow writes to report control block attributes (FC {@code BR}/{@code RP}), i.e. let clients
     * enable reporting.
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
}
