package alkaline.protocol.modern;

import alkaline.game.net.PacketBuffer;

/**
 * What the client tells the server about itself (26.3 {@code ClientInformation}), sent during configuration and
 * whenever a setting changes.
 *
 * @param language      locale such as {@code en_us} (at most 16 characters)
 * @param viewDistance  render distance in chunks; the server sends no more than this
 * @param chatMode      0 full, 1 commands only, 2 hidden
 * @param chatColors    whether chat colours are shown
 * @param skinParts     displayed skin layers: cape 1, jacket 2, left sleeve 4, right sleeve 8, left trouser 16,
 *                      right trouser 32, hat 64
 * @param rightHanded   main hand (vanilla's default is right)
 * @param textFiltering whether the server should filter chat for this player
 * @param listed        whether the player may appear in the server list's player sample
 * @param particles     0 all, 1 decreased, 2 minimal
 */
public record ClientOptions(String language, int viewDistance, int chatMode, boolean chatColors, int skinParts,
                            boolean rightHanded, boolean textFiltering, boolean listed, int particles) {
    /** Vanilla's first-start values with the given view distance and every skin layer shown. */
    public static ClientOptions defaults(int viewDistance) {
        return new ClientOptions("en_us", viewDistance, 0, true, 0x7F, true, false, true, 0);
    }

    void write(PacketBuffer out) {
        out.writeString(language)
                .writeByte(viewDistance)
                .writeVarInt(chatMode)
                .writeBoolean(chatColors)
                .writeByte(skinParts)
                .writeVarInt(rightHanded ? 1 : 0)
                .writeBoolean(textFiltering)
                .writeBoolean(listed)
                .writeVarInt(particles);
    }
}
