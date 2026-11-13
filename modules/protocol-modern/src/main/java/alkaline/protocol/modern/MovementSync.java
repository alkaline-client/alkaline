package alkaline.protocol.modern;

import java.io.IOException;

/**
 * What the client tells the server after each tick's movement, in 26.3's order: Player Abilities and Player
 * Command 6 go out during the tick when the client toggles flight or starts gliding ({@code LocalPlayer.aiStep}),
 * then {@code LocalPlayer.sendChanges} sends Player Input when the keys change, Player Command when sprinting
 * changes, and one move packet. Position goes out after more than 2e-4 blocks of movement or every 20 ticks,
 * rotation whenever it changes, and otherwise only a change of the ground or wall flags. Game thread only.
 */
final class MovementSync {
    private static final double MIN_MOVE_SQUARED = 2.0E-4 * 2.0E-4;
    private static final int POSITION_REMINDER_TICKS = 20;

    private final ModernSession session;
    private ModernMovement.Input lastInput = ModernMovement.Input.NONE;
    private boolean wasSprinting;
    private double lastX;
    private double lastY;
    private double lastZ;
    private float lastYaw;
    private float lastPitch;
    private boolean lastOnGround;
    private boolean lastHorizontalCollision;
    private int positionReminder;

    MovementSync(ModernSession session) {
        this.session = session;
    }

    void send(ModernMovement movement) throws IOException {
        if (movement.takeFlyingChanged()) {
            session.sendFlying(movement.flying());
        }
        if (movement.takeFallFlyingStarted()) {
            session.sendStartFallFlying();
        }
        if (!lastInput.equals(movement.input())) {
            session.sendInput(movement.input());
            lastInput = movement.input();
        }
        if (movement.sprinting() != wasSprinting) {
            wasSprinting = movement.sprinting();
            session.sendSprinting(wasSprinting);
        }
        double deltaX = movement.x() - lastX;
        double deltaY = movement.y() - lastY;
        double deltaZ = movement.z() - lastZ;
        positionReminder++;
        boolean move = deltaX * deltaX + deltaY * deltaY + deltaZ * deltaZ > MIN_MOVE_SQUARED
                || positionReminder >= POSITION_REMINDER_TICKS;
        boolean rotate = movement.yaw() != lastYaw || movement.pitch() != lastPitch;
        boolean onGround = movement.onGround();
        boolean wall = movement.horizontalCollision();
        if (move && rotate) {
            session.sendPositionRotation(movement.x(), movement.y(), movement.z(), movement.yaw(), movement.pitch(),
                    onGround, wall);
        } else if (move) {
            session.sendPosition(movement.x(), movement.y(), movement.z(), onGround, wall);
        } else if (rotate) {
            session.sendRotation(movement.yaw(), movement.pitch(), onGround, wall);
        } else if (onGround != lastOnGround || wall != lastHorizontalCollision) {
            session.sendStatusOnly(onGround, wall);
        }
        if (move) {
            lastX = movement.x();
            lastY = movement.y();
            lastZ = movement.z();
            positionReminder = 0;
        }
        if (rotate) {
            lastYaw = movement.yaw();
            lastPitch = movement.pitch();
        }
        lastOnGround = onGround;
        lastHorizontalCollision = wall;
    }
}
