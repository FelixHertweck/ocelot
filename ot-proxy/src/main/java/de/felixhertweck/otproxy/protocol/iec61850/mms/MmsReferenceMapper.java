package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Maps MMS names to IEC 61850 references and back. An MMS variable is addressed by domain (the
 * logical device, e.g. {@code RelayIEDPROT}) and item id {@code LN$FC$DO[$DA...]}; the matching IEC
 * reference is {@code LD/LN.DO[.DA...]} with functional constraint {@code FC}. Rule keys ({@code
 * rules.objects[].reference}) are the data object reference {@code LD/LN.DO}.
 */
public final class MmsReferenceMapper {

    private MmsReferenceMapper() {}

    /**
     * A parsed MMS name.
     *
     * @param domainId logical device
     * @param ln logical node name
     * @param fc functional constraint, or {@code null} if the item id names only the LN
     * @param path data object name followed by data attribute names; empty if the item id ends at
     *     the LN or at the FC
     */
    public record MmsReference(String domainId, String ln, String fc, List<String> path) {

        public MmsReference {
            path = List.copyOf(path);
        }

        /** {@code LD/LN.DO.DA...} (or {@code LD/LN} if there is no path). */
        public String iecReference() {
            StringBuilder sb = new StringBuilder(domainId).append('/').append(ln);
            for (String p : path) {
                sb.append('.').append(p);
            }
            return sb.toString();
        }

        /** The rule key {@code LD/LN.DO}, empty if the name does not reach a data object. */
        public Optional<String> dataObjectKey() {
            if (path.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(domainId + "/" + ln + "." + path.get(0));
        }

        /** The MMS item id {@code LN$FC$DO$DA...}. */
        public String itemId() {
            StringBuilder sb = new StringBuilder(ln);
            if (fc != null) {
                sb.append('$').append(fc);
            }
            for (String p : path) {
                sb.append('$').append(p);
            }
            return sb.toString();
        }
    }

    /**
     * Parses a domain-specific MMS name. Returns empty if the domain or item id is empty, contains
     * a character outside the ISO 9506 Identifier set {@code [A-Za-z0-9_$]} (e.g. NUL), or any
     * {@code $}-separated component is empty (e.g. {@code LN$$DO}).
     */
    public static Optional<MmsReference> fromMms(String domainId, String itemId) {
        if (!MmsCodec.isValidIdentifier(domainId)
                || domainId.indexOf('$') >= 0
                || !MmsCodec.isValidIdentifier(itemId)) {
            return Optional.empty();
        }
        String[] parts = itemId.split("\\$", -1);
        for (String part : parts) {
            if (part.isEmpty()) {
                return Optional.empty();
            }
        }
        String fc = parts.length > 1 ? parts[1] : null;
        List<String> path = new ArrayList<>();
        for (int i = 2; i < parts.length; i++) {
            path.add(parts[i]);
        }
        return Optional.of(new MmsReference(domainId, parts[0], fc, path));
    }

    /**
     * Builds the MMS name for an IEC reference {@code LD/LN.DO[.DA...]} and functional constraint.
     */
    public static Optional<MmsReference> fromIec(String iecReference, String fc) {
        if (iecReference == null || fc == null || fc.isEmpty()) {
            return Optional.empty();
        }
        int slash = iecReference.indexOf('/');
        if (slash <= 0) {
            return Optional.empty();
        }
        String[] parts = iecReference.substring(slash + 1).split("\\.", -1);
        for (String part : parts) {
            if (part.isEmpty()) {
                return Optional.empty();
            }
        }
        return Optional.of(
                new MmsReference(
                        iecReference.substring(0, slash),
                        parts[0],
                        fc,
                        List.of(parts).subList(1, parts.length)));
    }
}
