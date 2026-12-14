package de.felixhertweck.simulator.model;

public final class Iec61850References {

    /** IED name used when the {@code IED_NAME} environment variable is not set. */
    public static final String DEFAULT_IED_NAME = "SIP1";

    /**
     * IED name of this simulator instance, prefix of every object reference. Configurable via the
     * {@code IED_NAME} environment variable so that several simulators in one substation can carry
     * distinct names (IEC 61850 requires unique IED names within a substation).
     */
    public static final String IED_NAME = resolveIedName(System.getenv("IED_NAME"));

    private Iec61850References() {}

    static String resolveIedName(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT_IED_NAME;
        }
        String name = value.trim();
        if (!name.matches("[A-Za-z][A-Za-z0-9_]{0,63}")) {
            throw new IllegalArgumentException("Invalid IED_NAME: " + value);
        }
        return name;
    }

    // MMXU — hosted in <IED>VI3p1_OperationalValues with Siemens LN prefixes:
    //   PPRE_MMXU1 carries power/frequency, RPRE_MMXU1 carries currents/voltages.
    public static final String MMXU_HZ_MAG_F =
            IED_NAME + "VI3p1_OperationalValues/PPRE_MMXU1.Hz.mag.f";
    public static final String MMXU_TOTW_MAG_F =
            IED_NAME + "VI3p1_OperationalValues/PPRE_MMXU1.TotW.mag.f";
    public static final String MMXU_A_PHSA_MAG_F =
            IED_NAME + "VI3p1_OperationalValues/RPRE_MMXU1.A.phsA.cVal.mag.f";
    public static final String MMXU_A_PHSB_MAG_F =
            IED_NAME + "VI3p1_OperationalValues/RPRE_MMXU1.A.phsB.cVal.mag.f";
    public static final String MMXU_A_PHSC_MAG_F =
            IED_NAME + "VI3p1_OperationalValues/RPRE_MMXU1.A.phsC.cVal.mag.f";
    public static final String MMXU_PPV_PHSAB_MAG_F =
            IED_NAME + "VI3p1_OperationalValues/RPRE_MMXU1.PPV.phsAB.cVal.mag.f";
    public static final String MMXU_PPV_PHSBC_MAG_F =
            IED_NAME + "VI3p1_OperationalValues/RPRE_MMXU1.PPV.phsBC.cVal.mag.f";
    public static final String MMXU_PPV_PHSCA_MAG_F =
            IED_NAME + "VI3p1_OperationalValues/RPRE_MMXU1.PPV.phsCA.cVal.mag.f";

    // PTOC — hosted in <IED>VI3p1_5051OC3phase1 as ID_PTOC1 (definite-time 50/51 stage)
    public static final String PTOC_STR_GENERAL =
            IED_NAME + "VI3p1_5051OC3phase1/ID_PTOC1.Str.general";
    public static final String PTOC_OP_GENERAL =
            IED_NAME + "VI3p1_5051OC3phase1/ID_PTOC1.Op.general";

    // XCBR — hosted in <IED>CB1. Status-only on the physical SIPROTEC (ctlModel=0);
    // kept here only for status reads and to explicitly reject stray control writes.
    public static final String XCBR_POS_STVAL = IED_NAME + "CB1/XCBR1.Pos.stVal";
    public static final String XCBR_POS_OPER_CTLVAL = IED_NAME + "CB1/XCBR1.Pos.Oper.ctlVal";
    public static final String XCBR_POS_CTL_MODEL = IED_NAME + "CB1/XCBR1.Pos.ctlModel";

    // CSWI — hosted in <IED>CB1. The actual control path on the physical SIPROTEC (ctlModel 4
    // there; the simulator serves sbo-with-normal-security, see ProtectionRelaySimulator).
    public static final String CSWI_POS_OPER_CTLVAL = IED_NAME + "CB1/CSWI1.Pos.Oper.ctlVal";
    public static final String CSWI_POS_CTL_MODEL = IED_NAME + "CB1/CSWI1.Pos.ctlModel";
}
