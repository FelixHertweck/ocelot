package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import de.felixhertweck.otproxy.config.Iec61850PointRuleConfig;
import de.felixhertweck.otproxy.config.RulesConfig;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsReferenceMapper.MmsReference;

/**
 * Decides which parts of the IED are visible to clients (ADR section 3.2): Logical Node
 * granularity, plus an optional functional-constraint restriction.
 *
 * <p>Logical Node visibility applies only when {@code rules.default_action.read} is {@code DENY}:
 * then a Logical Node {@code LD/LN} is visible if an object rule with {@code allow_read: true}
 * names a data object in it ({@code LD/LN.DO}); {@code LLN0} and {@code LPHD[n]} are always
 * visible. The FC restriction ({@code rules.iec61850_services.readable_fcs}) is independent of
 * that; FC {@code CO} is never restricted here (control items are governed by the control rules).
 *
 * <p>All name comparisons are case-insensitive: an IED that matches names case-insensitively must
 * not be addressable through a spelling the policy treats differently.
 */
public final class MmsReadPolicy {

    private static final Pattern SYSTEM_LPHD = Pattern.compile("LPHD[0-9]*");

    private final boolean hideLns;
    private final Set<String> visibleLns;
    private final Set<String> readableFcs;

    private MmsReadPolicy(boolean hideLns, Set<String> visibleLns, Set<String> readableFcs) {
        this.hideLns = hideLns;
        this.visibleLns = visibleLns;
        this.readableFcs = readableFcs;
    }

    /** Everything is visible. */
    public static MmsReadPolicy permissive() {
        return new MmsReadPolicy(false, Set.of(), null);
    }

    public static MmsReadPolicy from(RulesConfig rules) {
        if (rules == null) {
            return permissive();
        }
        Set<String> fcs = null;
        List<String> configured =
                rules.getIec61850Services() != null
                        ? rules.getIec61850Services().getReadableFcs()
                        : null;
        if (configured != null && !configured.isEmpty()) {
            fcs = new HashSet<>();
            for (String fc : configured) {
                fcs.add(fc.trim().toUpperCase(Locale.ROOT));
            }
        }
        boolean hide = "DENY".equalsIgnoreCase(rules.getDefaultReadAction());
        Set<String> lns = new HashSet<>();
        if (hide && rules.getObjects() != null) {
            for (Iec61850PointRuleConfig object : rules.getObjects()) {
                String ref = object.getReference();
                if (object.isAllowRead() && ref != null && ref.contains(".")) {
                    // "RelayIEDPROT/XCBR1.Pos" -> "relayiedprot/xcbr1"
                    lns.add(ref.substring(0, ref.indexOf('.')).toLowerCase(Locale.ROOT));
                }
            }
        }
        return new MmsReadPolicy(hide, lns, fcs);
    }

    /** True if {@code LD/LN} is hidden from clients. */
    public boolean isLnHidden(String domainId, String ln) {
        if (!hideLns) {
            return false;
        }
        if (isSystemLn(ln)) {
            return false;
        }
        return !visibleLns.contains((domainId + "/" + ln).toLowerCase(Locale.ROOT));
    }

    /**
     * {@code LLN0} exactly, or {@code LPHD} followed by an optional instance number (any case). A
     * prefix match would make e.g. {@code LLN0MMXU1} always visible.
     */
    static boolean isSystemLn(String ln) {
        String upper = ln.toUpperCase(Locale.ROOT);
        return upper.equals("LLN0") || SYSTEM_LPHD.matcher(upper).matches();
    }

    /** True if items with this functional constraint may be read ({@code null} and CO: always). */
    public boolean isFcReadable(String fc) {
        return readableFcs == null
                || fc == null
                || "CO".equalsIgnoreCase(fc)
                || readableFcs.contains(fc.toUpperCase(Locale.ROOT));
    }

    /**
     * True if the MMS name is hidden: its Logical Node is hidden, its FC is not readable, or it
     * cannot be parsed (fail-closed).
     */
    public boolean isHidden(String domainId, String itemId) {
        return isHidden(domainId, itemId, true);
    }

    /**
     * Like {@link #isHidden(String, String)}; with {@code checkFc == false} only the Logical Node
     * counts (for data set names, whose second component is not a functional constraint).
     */
    public boolean isHidden(String domainId, String itemId, boolean checkFc) {
        Optional<MmsReference> parsed = MmsReferenceMapper.fromMms(domainId, itemId);
        if (parsed.isEmpty()) {
            return true;
        }
        MmsReference ref = parsed.get();
        return isLnHidden(ref.domainId(), ref.ln()) || (checkFc && !isFcReadable(ref.fc()));
    }

    /** Whether any filtering of GetNameList / attribute responses is configured. */
    public boolean filters() {
        return hideLns || readableFcs != null;
    }
}
