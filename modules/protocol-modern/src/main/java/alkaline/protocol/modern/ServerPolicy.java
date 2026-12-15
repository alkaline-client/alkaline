package alkaline.protocol.modern;

import java.util.UUID;

/**
 * Decisions a server asks the player for while the connection runs on the reader thread. The answers are needed
 * before the protocol can continue, so they are synchronous; a UI implementation blocks until the player
 * chooses.
 */
public interface ServerPolicy {
    /** A server resource pack's answer, by wire ordinal (26.3 {@code ServerboundResourcePackPacket.Action}). */
    enum PackAnswer {
        SUCCESSFULLY_LOADED, DECLINED, FAILED_DOWNLOAD, ACCEPTED, DOWNLOADED, INVALID_URL, FAILED_RELOAD, DISCARDED
    }

    /** Declines resource packs and the code of conduct: what a client without UI can honestly answer. */
    ServerPolicy DECLINE = new ServerPolicy() {
    };

    /** Accepts the code of conduct and declines resource packs (diagnostics and tests). */
    ServerPolicy ACCEPT_CODE_OF_CONDUCT = new ServerPolicy() {
        @Override
        public boolean acceptCodeOfConduct(String text) {
            return true;
        }
    };

    /** The server's code of conduct (26.x); false leaves the server, as vanilla does when the player declines. */
    default boolean acceptCodeOfConduct(String text) {
        return false;
    }

    /** A pack the server pushes; {@code prompt} is its message as plain text, or null. */
    default PackAnswer resourcePack(UUID id, String url, String hash, boolean required, String prompt) {
        return PackAnswer.DECLINED;
    }

    /** The server popped a previously pushed pack, or all server packs when {@code id} is null. */
    default void resourcePackPop(UUID id) {
    }
}
