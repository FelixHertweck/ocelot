package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import de.felixhertweck.otproxy.config.Iec61850PointRuleConfig;
import de.felixhertweck.otproxy.config.RulesConfig;

/**
 * Decides which Logical Nodes a client may read (ADR section 3.2). Requests only: nothing the IED
 * returns is filtered.
 *
 * <p>If {@code rules.default_action.read} is not {@code DENY}, every Logical Node is readable.
 * Otherwise a Logical Node {@code LD/LN} is readable if an object rule with {@code allow_read:
 * true} names a data object in it ({@code LD/LN.DO}); {@code LLN0} and {@code LPHD[n]} are always
 * readable. Names are compared case-insensitively.
 */
public final class MmsReadPolicy {

    private static final Pattern SYSTEM_LPHD = Pattern.compile("LPHD[0-9]*");

    private final boolean defaultAllow;
    private final Set<String> readableLns;

    private MmsReadPolicy(boolean defaultAllow, Set<String> readableLns) {
        this.defaultAllow = defaultAllow;
        this.readableLns = readableLns;
    }

    /** Everything is readable. */
    public static MmsReadPolicy permissive() {
        return new MmsReadPolicy(true, Set.of());
    }

    public static MmsReadPolicy from(RulesConfig rules) {
        if (rules == null) {
            return permissive();
        }
        boolean allow = !"DENY".equalsIgnoreCase(rules.getDefaultReadAction());
        Set<String> lns = new HashSet<>();
        if (!allow && rules.getObjects() != null) {
            for (Iec61850PointRuleConfig object : rules.getObjects()) {
                String ref = object.getReference();
                if (object.isAllowRead() && ref != null && ref.contains(".")) {
                    // "RelayIEDPROT/XCBR1.Pos" -> "relayiedprot/xcbr1"
                    lns.add(ref.substring(0, ref.indexOf('.')).toLowerCase(Locale.ROOT));
                }
            }
        }
        return new MmsReadPolicy(allow, lns);
    }

    /** True if the read default is ALLOW (so data sets, whose members are unknown, may be read). */
    public boolean defaultAllows() {
        return defaultAllow;
    }

    /** True if {@code LD/LN} may be read. */
    public boolean isLnReadable(String domainId, String ln) {
        return defaultAllow
                || isSystemLn(ln)
                || readableLns.contains((domainId + "/" + ln).toLowerCase(Locale.ROOT));
    }

    /**
     * {@code LLN0} exactly, or {@code LPHD} followed by an optional instance number (any case). A
     * prefix match would make e.g. {@code LLN0MMXU1} always readable.
     */
    static boolean isSystemLn(String ln) {
        String upper = ln.toUpperCase(Locale.ROOT);
        return upper.equals("LLN0") || SYSTEM_LPHD.matcher(upper).matches();
    }
}
