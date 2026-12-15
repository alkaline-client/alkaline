package alkaline.version;

/**
 * A protocol family (decision 0029). Families differ in code: wire format, connection phases and block model.
 * Releases inside a family differ only in their {@link VersionData} bundle and small codec variants keyed by
 * protocol number.
 */
public enum Family {
    /** Protocol 47: Minecraft 1.8.9 (and 1.8.8 servers). Block states are {@code id << 4 | metadata}. */
    LEGACY,
    /** Protocol 777 and later: Minecraft 26.3 onward. Block states are global ids from the server's registry. */
    MODERN
}
