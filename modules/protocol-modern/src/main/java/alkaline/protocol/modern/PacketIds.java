package alkaline.protocol.modern;

import alkaline.version.PacketTable;
import alkaline.version.PacketTable.Direction;

/**
 * The packet ids this codec handles, resolved once per session from the release's packet table (decision 0029:
 * ids are data). Decoding switches on these ints. A packet the codec cannot work without is required, so a
 * release that renamed or dropped it fails when the session starts, not halfway through a join. Optional ones
 * are -1 when the release lacks them.
 */
final class PacketIds {
    private static final Direction IN = Direction.CLIENTBOUND;
    private static final Direction OUT = Direction.SERVERBOUND;

    // ---- handshake --------------------------------------------------------------------------------------
    final int intention;

    // ---- login ------------------------------------------------------------------------------------------
    final int loginDisconnect;
    final int loginHello;
    final int loginFinished;
    final int loginCompression;
    final int loginCustomQuery;
    final int loginCookieRequest;
    final int loginHelloOut;
    final int loginKey;
    final int loginCustomQueryAnswer;
    final int loginAcknowledged;
    final int loginCookieResponse;

    // ---- configuration ----------------------------------------------------------------------------------
    final int configCookieRequest;
    final int configCustomPayload;
    final int configDisconnect;
    final int configFinish;
    final int configKeepAlive;
    final int configPing;
    final int configRegistryData;
    final int configResourcePackPush;
    final int configStoreCookie;
    final int configTransfer;
    final int configEnabledFeatures;
    final int configUpdateTags;
    final int configSelectKnownPacks;
    final int configCodeOfConduct;
    final int configClientInformation;
    final int configCookieResponse;
    final int configCustomPayloadOut;
    final int configFinishOut;
    final int configKeepAliveOut;
    final int configPong;
    final int configResourcePackOut;
    final int configSelectKnownPacksOut;
    final int configAcceptCodeOfConduct;

    // ---- play, clientbound ------------------------------------------------------------------------------
    final int playLogin;
    final int playKeepAlive;
    final int playPing;
    final int playDisconnect;
    final int playPlayerPosition;
    final int playPlayerRotation;
    final int playChunkBatchStart;
    final int playChunkBatchFinished;
    final int playLevelChunk;
    final int playForgetChunk;
    final int playLightUpdate;
    final int playBlockUpdate;
    final int playSectionBlocksUpdate;
    final int playSetChunkCacheCenter;
    final int playGameEvent;
    final int playDefaultSpawn;
    final int playSetHealth;
    final int playRespawn;
    final int playStartConfiguration;
    final int playSystemChat;
    final int playCustomPayload;
    final int playResourcePackPush;
    final int playCookieRequest;
    final int playStoreCookie;
    final int playTransfer;
    final int playUpdateTags;
    final int playSetTime;
    final int playContainerContent;
    final int playContainerSlot;
    final int playPlayerInventory;
    final int playCursorItem;
    final int playOpenScreen;
    final int playContainerClose;
    final int playContainerData;
    final int playHeldSlot;
    final int playPlayerChat;
    final int playDisguisedChat;
    final int playDeleteChat;
    final int playUpdateAttributes;
    final int playSetEntityMotion;
    final int playExplode;
    final int playPlayerAbilities;
    final int playUpdateMobEffect;
    final int playRemoveMobEffect;
    final int playSetEntityData;
    final int playInitializeBorder;
    final int playSetBorderCenter;
    final int playSetBorderLerpSize;
    final int playSetBorderSize;

    // ---- play, serverbound ------------------------------------------------------------------------------
    final int playAcceptTeleportation;
    final int playPlayerInput;
    final int playPlayerCommand;
    final int playClientCommand;
    final int playPlayerAbilitiesOut;
    final int playMovePos;
    final int playMovePosRot;
    final int playMoveRot;
    final int playMoveStatusOnly;
    final int playClientTickEnd;
    final int playPlayerLoaded;
    final int playChunkBatchReceived;
    final int playKeepAliveOut;
    final int playPong;
    final int playConfigurationAcknowledged;
    final int playClientInformation;
    final int playResourcePackOut;
    final int playCookieResponse;
    final int playChatCommand;
    final int playContainerClick;
    final int playContainerCloseOut;
    final int playSetCarriedItem;
    final int playPlayerAction;
    final int playChat;
    final int playChatAck;
    final int playChatSessionUpdate;

    PacketIds(PacketTable table) {
        intention = table.require("handshake", OUT, "intention");

        loginDisconnect = table.require("login", IN, "login_disconnect");
        loginHello = table.require("login", IN, "hello");
        loginFinished = table.require("login", IN, "login_finished");
        loginCompression = table.require("login", IN, "login_compression");
        loginCustomQuery = table.require("login", IN, "custom_query");
        loginCookieRequest = table.id("login", IN, "cookie_request");
        loginHelloOut = table.require("login", OUT, "hello");
        loginKey = table.require("login", OUT, "key");
        loginCustomQueryAnswer = table.require("login", OUT, "custom_query_answer");
        loginAcknowledged = table.require("login", OUT, "login_acknowledged");
        loginCookieResponse = table.id("login", OUT, "cookie_response");

        configCookieRequest = table.id("configuration", IN, "cookie_request");
        configCustomPayload = table.require("configuration", IN, "custom_payload");
        configDisconnect = table.require("configuration", IN, "disconnect");
        configFinish = table.require("configuration", IN, "finish_configuration");
        configKeepAlive = table.require("configuration", IN, "keep_alive");
        configPing = table.require("configuration", IN, "ping");
        configRegistryData = table.require("configuration", IN, "registry_data");
        configResourcePackPush = table.id("configuration", IN, "resource_pack_push");
        configStoreCookie = table.id("configuration", IN, "store_cookie");
        configTransfer = table.id("configuration", IN, "transfer");
        configEnabledFeatures = table.require("configuration", IN, "update_enabled_features");
        configUpdateTags = table.require("configuration", IN, "update_tags");
        configSelectKnownPacks = table.require("configuration", IN, "select_known_packs");
        configCodeOfConduct = table.id("configuration", IN, "code_of_conduct");
        configClientInformation = table.require("configuration", OUT, "client_information");
        configCookieResponse = table.id("configuration", OUT, "cookie_response");
        configCustomPayloadOut = table.require("configuration", OUT, "custom_payload");
        configFinishOut = table.require("configuration", OUT, "finish_configuration");
        configKeepAliveOut = table.require("configuration", OUT, "keep_alive");
        configPong = table.require("configuration", OUT, "pong");
        configResourcePackOut = table.id("configuration", OUT, "resource_pack");
        configSelectKnownPacksOut = table.require("configuration", OUT, "select_known_packs");
        configAcceptCodeOfConduct = table.id("configuration", OUT, "accept_code_of_conduct");

        playLogin = table.require("play", IN, "login");
        playKeepAlive = table.require("play", IN, "keep_alive");
        playPing = table.require("play", IN, "ping");
        playDisconnect = table.require("play", IN, "disconnect");
        playPlayerPosition = table.require("play", IN, "player_position");
        playPlayerRotation = table.id("play", IN, "player_rotation");
        playChunkBatchStart = table.require("play", IN, "chunk_batch_start");
        playChunkBatchFinished = table.require("play", IN, "chunk_batch_finished");
        playLevelChunk = table.require("play", IN, "level_chunk_with_light");
        playForgetChunk = table.require("play", IN, "forget_level_chunk");
        playLightUpdate = table.require("play", IN, "light_update");
        playBlockUpdate = table.require("play", IN, "block_update");
        playSectionBlocksUpdate = table.require("play", IN, "section_blocks_update");
        playSetChunkCacheCenter = table.id("play", IN, "set_chunk_cache_center");
        playGameEvent = table.require("play", IN, "game_event");
        playDefaultSpawn = table.id("play", IN, "set_default_spawn_position");
        playSetHealth = table.require("play", IN, "set_health");
        playRespawn = table.require("play", IN, "respawn");
        playStartConfiguration = table.require("play", IN, "start_configuration");
        playSystemChat = table.require("play", IN, "system_chat");
        playCustomPayload = table.require("play", IN, "custom_payload");
        playResourcePackPush = table.id("play", IN, "resource_pack_push");
        playCookieRequest = table.id("play", IN, "cookie_request");
        playStoreCookie = table.id("play", IN, "store_cookie");
        playTransfer = table.id("play", IN, "transfer");
        playUpdateTags = table.require("play", IN, "update_tags");
        playSetTime = table.id("play", IN, "set_time");
        playContainerContent = table.require("play", IN, "container_set_content");
        playContainerSlot = table.require("play", IN, "container_set_slot");
        playPlayerInventory = table.require("play", IN, "set_player_inventory");
        playCursorItem = table.require("play", IN, "set_cursor_item");
        playOpenScreen = table.require("play", IN, "open_screen");
        playContainerClose = table.require("play", IN, "container_close");
        playContainerData = table.require("play", IN, "container_set_data");
        playHeldSlot = table.require("play", IN, "set_held_slot");
        playPlayerChat = table.require("play", IN, "player_chat");
        playDisguisedChat = table.require("play", IN, "disguised_chat");
        playDeleteChat = table.id("play", IN, "delete_chat");
        playUpdateAttributes = table.require("play", IN, "update_attributes");
        playSetEntityMotion = table.require("play", IN, "set_entity_motion");
        playExplode = table.require("play", IN, "explode");
        playPlayerAbilities = table.require("play", IN, "player_abilities");
        playUpdateMobEffect = table.require("play", IN, "update_mob_effect");
        playRemoveMobEffect = table.require("play", IN, "remove_mob_effect");
        playSetEntityData = table.require("play", IN, "set_entity_data");
        playInitializeBorder = table.require("play", IN, "initialize_border");
        playSetBorderCenter = table.require("play", IN, "set_border_center");
        playSetBorderLerpSize = table.require("play", IN, "set_border_lerp_size");
        playSetBorderSize = table.require("play", IN, "set_border_size");

        playAcceptTeleportation = table.require("play", OUT, "accept_teleportation");
        playPlayerInput = table.require("play", OUT, "player_input");
        playPlayerCommand = table.require("play", OUT, "player_command");
        playClientCommand = table.require("play", OUT, "client_command");
        playPlayerAbilitiesOut = table.require("play", OUT, "player_abilities");
        playMovePos = table.require("play", OUT, "move_player_pos");
        playMovePosRot = table.require("play", OUT, "move_player_pos_rot");
        playMoveRot = table.require("play", OUT, "move_player_rot");
        playMoveStatusOnly = table.require("play", OUT, "move_player_status_only");
        playClientTickEnd = table.require("play", OUT, "client_tick_end");
        playPlayerLoaded = table.require("play", OUT, "player_loaded");
        playChunkBatchReceived = table.require("play", OUT, "chunk_batch_received");
        playKeepAliveOut = table.require("play", OUT, "keep_alive");
        playPong = table.require("play", OUT, "pong");
        playConfigurationAcknowledged = table.require("play", OUT, "configuration_acknowledged");
        playClientInformation = table.require("play", OUT, "client_information");
        playResourcePackOut = table.id("play", OUT, "resource_pack");
        playCookieResponse = table.id("play", OUT, "cookie_response");
        playChatCommand = table.require("play", OUT, "chat_command");
        playContainerClick = table.require("play", OUT, "container_click");
        playContainerCloseOut = table.require("play", OUT, "container_close");
        playSetCarriedItem = table.require("play", OUT, "set_carried_item");
        playPlayerAction = table.require("play", OUT, "player_action");
        playChat = table.require("play", OUT, "chat");
        playChatAck = table.require("play", OUT, "chat_ack");
        playChatSessionUpdate = table.require("play", OUT, "chat_session_update");
    }
}
