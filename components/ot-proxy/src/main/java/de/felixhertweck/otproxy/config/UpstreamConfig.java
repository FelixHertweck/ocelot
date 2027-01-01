package de.felixhertweck.otproxy.config;

public class UpstreamConfig {
    private String host = "127.0.0.1";
    private int port = 502;

    // IEC 61850 only: OSI addressing used when the proxy associates with the IED. Selectors are
    // hex strings (e.g. "0001"), AP titles dotted OIDs (e.g. "1.1.999.1.1"). Unset = default.
    private String tselLocal = "0000";
    private String tselRemote = "0001";
    private String pselLocal;
    private String pselRemote;
    private String sselLocal;
    private String sselRemote;
    private String apTitleCalled;
    private String apTitleCalling;
    private Integer aeQualifierCalled;
    private Integer aeQualifierCalling;

    // IEC 61850 only: see isForceTestFlag().
    private boolean forceTestFlag;

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    /** Local transport selector, hex; default {@code 0000}. */
    public String getTselLocal() {
        return tselLocal;
    }

    public void setTselLocal(String tselLocal) {
        this.tselLocal = tselLocal;
    }

    /** Remote (IED) transport selector, hex; default {@code 0001}. */
    public String getTselRemote() {
        return tselRemote;
    }

    public void setTselRemote(String tselRemote) {
        this.tselRemote = tselRemote;
    }

    /** Local presentation selector, hex; default {@code 00000001}. */
    public String getPselLocal() {
        return pselLocal;
    }

    public void setPselLocal(String pselLocal) {
        this.pselLocal = pselLocal;
    }

    /** Remote presentation selector, hex; default {@code 00000001}. */
    public String getPselRemote() {
        return pselRemote;
    }

    public void setPselRemote(String pselRemote) {
        this.pselRemote = pselRemote;
    }

    /** Local session selector, hex; default {@code 0001}. */
    public String getSselLocal() {
        return sselLocal;
    }

    public void setSselLocal(String sselLocal) {
        this.sselLocal = sselLocal;
    }

    /** Remote session selector, hex; default {@code 0001}. */
    public String getSselRemote() {
        return sselRemote;
    }

    public void setSselRemote(String sselRemote) {
        this.sselRemote = sselRemote;
    }

    /** Called AP title (dotted OID); default {@code 1.1.999.1.1}. */
    public String getApTitleCalled() {
        return apTitleCalled;
    }

    public void setApTitleCalled(String apTitleCalled) {
        this.apTitleCalled = apTitleCalled;
    }

    /** Calling AP title (dotted OID); default {@code 1.1.999.1}. */
    public String getApTitleCalling() {
        return apTitleCalling;
    }

    public void setApTitleCalling(String apTitleCalling) {
        this.apTitleCalling = apTitleCalling;
    }

    /** Called AE qualifier; default 12. */
    public Integer getAeQualifierCalled() {
        return aeQualifierCalled;
    }

    public void setAeQualifierCalled(Integer aeQualifierCalled) {
        this.aeQualifierCalled = aeQualifierCalled;
    }

    /** Calling AE qualifier; default 12. */
    public Integer getAeQualifierCalling() {
        return aeQualifierCalling;
    }

    public void setAeQualifierCalling(Integer aeQualifierCalling) {
        this.aeQualifierCalling = aeQualifierCalling;
    }

    /**
     * Whether the proxy sets the {@code Test} flag of every control command it forwards; default
     * {@code false}. Only for a test bench whose IED is in test mode: such an IED rejects commands
     * without the flag, and an IED in normal operation does not execute commands with it.
     */
    public boolean isForceTestFlag() {
        return forceTestFlag;
    }

    public void setForceTestFlag(boolean forceTestFlag) {
        this.forceTestFlag = forceTestFlag;
    }
}
