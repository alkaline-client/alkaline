package alkaline.protocol.modern;

import alkaline.version.BlockTable;
import alkaline.version.StateTable;
import alkaline.version.StateTable.StateFlag;

/**
 * Fluid heights and currents for movement, ported from 26.3 {@code FluidState}, {@code FlowingFluid} and
 * {@code WaterFluid}/{@code LavaFluid}. Each block state's fluid comes from the version store (its fluid and
 * amount); a flowing fluid with amount 8 is a falling column, as vanilla's {@code FALLING} property says.
 */
final class ModernFluids {
    static final int NONE = 0;
    static final int WATER = 1;
    static final int LAVA = 2;

    /** Plane.HORIZONTAL order: north, east, south, west. */
    private static final int[] STEP_X = {0, 1, 0, -1};
    private static final int[] STEP_Z = {-1, 0, 1, 0};
    private static final StateFlag[] FACES = {StateFlag.STURDY_NORTH, StateFlag.STURDY_EAST,
        StateFlag.STURDY_SOUTH, StateFlag.STURDY_WEST};

    private final BlockTable blocks;
    private final StateTable states;
    private final byte[] kind;
    private final byte[] amount;
    private final boolean[] source;
    private final int ice;
    private final int frostedIce;

    ModernFluids(BlockTable blocks) {
        this.blocks = blocks;
        this.states = blocks.states();
        int count = blocks.stateCount();
        kind = new byte[count];
        amount = new byte[count];
        source = new boolean[count];
        int waterBlock = block("water");
        int lavaBlock = block("lava");
        for (int state = 0; state < count; state++) {
            String fluid = states.fluid(state);
            if (fluid == null) {
                continue;
            }
            kind[state] = (byte) (fluid.endsWith("water") ? WATER : fluid.endsWith("lava") ? LAVA : NONE);
            amount[state] = (byte) states.fluidAmount(state);
            int blockId = blocks.blockOfState(state);
            if (blockId == waterBlock || blockId == lavaBlock) {
                // 26.4 merged flowing_water/flowing_lava into water/lava with FlowingFluid.SOURCE; level == 0 is source.
                source[state] = blocks.value(state, "level") == 0;
            } else {
                source[state] = fluid.equals("water") || fluid.equals("lava");
            }
        }
        ice = block("ice");
        frostedIce = block("frosted_ice");
    }

    private int block(String name) {
        for (int id = 0; id < blocks.count(); id++) {
            if (blocks.known(id) && blocks.name(id).equals(name)) {
                return id;
            }
        }
        return -1;
    }

    int kind(int state) {
        return kind[state];
    }

    /** FlowingFluid.getOwnHeight: amount / 9. */
    float ownHeight(int state) {
        return amount[state] / 9.0F;
    }

    private boolean falling(int state) {
        return !source[state] && amount[state] == 8;
    }

    /** FlowingFluid.getHeight: a full block under the same fluid, else its own height. */
    float height(ModernWorld world, int x, int y, int z, int state) {
        return kind[world.state(x, y + 1, z)] == kind[state] ? 1.0F : ownHeight(state);
    }

    /** FluidState.getHeightForCamera: a source under a sturdy ceiling fills the block. */
    float heightForCamera(ModernWorld world, int x, int y, int z, int state) {
        if (source[state] && states.has(world.state(x, y + 1, z), StateFlag.STURDY_DOWN)) {
            return 1.0F;
        }
        return height(world, x, y, z, state);
    }

    /** FlowingFluid.getFlow, normalized ({x, y, z}). */
    double[] flow(ModernWorld world, int x, int y, int z, int state, boolean[] blocksFluidFlow) {
        int fluid = kind[state];
        double flowX = 0.0;
        double flowZ = 0.0;
        float own = ownHeight(state);
        for (int direction = 0; direction < 4; direction++) {
            int nx = x + STEP_X[direction];
            int nz = z + STEP_Z[direction];
            int neighbour = world.state(nx, y, nz);
            if (!affectsFlow(fluid, neighbour)) {
                continue;
            }
            float neighbourHeight = ownHeight(neighbour);
            float distance = 0.0F;
            if (neighbourHeight == 0.0F) {
                int block = blocks.blockOfState(neighbour);
                if (!(blocksFluidFlow != null && block >= 0 && block < blocksFluidFlow.length
                        && blocksFluidFlow[block])) {
                    int below = world.state(nx, y - 1, nz);
                    if (affectsFlow(fluid, below)) {
                        neighbourHeight = ownHeight(below);
                        if (neighbourHeight > 0.0F) {
                            distance = own - (neighbourHeight - 0.8888889F);
                        }
                    }
                }
            } else if (neighbourHeight > 0.0F) {
                distance = own - neighbourHeight;
            }
            if (distance != 0.0F) {
                flowX += STEP_X[direction] * distance;
                flowZ += STEP_Z[direction] * distance;
            }
        }
        double[] flow = {flowX, 0.0, flowZ};
        if (falling(state)) {
            for (int direction = 0; direction < 4; direction++) {
                int nx = x + STEP_X[direction];
                int nz = z + STEP_Z[direction];
                if (solidFace(world, nx, y, nz, direction, fluid) || solidFace(world, nx, y + 1, nz, direction, fluid)) {
                    flow = normalize(flow);
                    flow[1] -= 6.0;
                    break;
                }
            }
        }
        return normalize(flow);
    }

    private boolean affectsFlow(int fluid, int neighbour) {
        return kind[neighbour] == NONE || kind[neighbour] == fluid;
    }

    /** FlowingFluid.isSolidFace for a horizontal direction (vanilla asks the neighbour's face on that side). */
    private boolean solidFace(ModernWorld world, int x, int y, int z, int direction, int fluid) {
        int state = world.state(x, y, z);
        if (kind[state] == fluid) {
            return false;
        }
        int block = blocks.blockOfState(state);
        if (block == ice || block == frostedIce) {
            return false;
        }
        return states.has(state, FACES[direction]);
    }

    /** Vec3.normalize: below 1e-5 (a float) it is zero. */
    static double[] normalize(double[] vector) {
        double length = Math.sqrt(vector[0] * vector[0] + vector[1] * vector[1] + vector[2] * vector[2]);
        if (length < 1.0E-5F) {
            return new double[3];
        }
        return new double[] {vector[0] / length, vector[1] / length, vector[2] / length};
    }
}
