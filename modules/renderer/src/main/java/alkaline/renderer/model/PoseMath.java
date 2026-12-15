package alkaline.renderer.model;

/**
 * Resolves a {@link ModelPose} into one affine 3x4 row-major matrix per part (12 floats: three rows of
 * {@code [r0 r1 r2 t]}), the layout the entity shader reads. Hidden parts, and children of hidden parts,
 * receive a zero matrix so their triangles collapse.
 */
public final class PoseMath {
    public static final int FLOATS_PER_PART = 12;

    private PoseMath() {
    }

    /**
     * @param root column-major 4x4 model-to-world transform (block units)
     * @param out receives {@code partCount * 12} floats
     */
    public static void resolve(ModelPose pose, float[] root, float[] out) {
        resolve(pose, root, out, true);
    }

    /**
     * {@link #resolve} without hiding: every part gets its matrix whether it is visible or not, so models that
     * share a skeleton (a body and the armor over it) can share the matrices and differ only in
     * {@link #visibleMask}.
     */
    public static void resolveAll(ModelPose pose, float[] root, float[] out) {
        resolve(pose, root, out, false);
    }

    /** Bit {@code n} is set when part {@code n} draws: it is visible and so is every parent above it. */
    public static long visibleMask(ModelPose pose) {
        CuboidModel model = pose.model();
        int parts = model.partCount();
        long visible = 0L;
        for (int part = 0; part < parts; part++) {
            int parent = model.parent(part);
            if (pose.visible[part] && (parent < 0 || (visible >>> parent & 1L) != 0)) {
                visible |= 1L << part;
            }
        }
        return visible;
    }

    /**
     * Resolves only {@code partIndex} and its ancestor chain from {@code root}, writing the resulting
     * column-major 4x4 transform into {@code outMat4} without resolving unrelated parts.
     */
    public static void resolvePart(ModelPose pose, float[] root, int partIndex, float[] outMat4) {
        if (root.length != 16 || outMat4.length < 16) {
            throw new IllegalArgumentException("resolvePart requires 16-float root and output matrices.");
        }
        CuboidModel model = pose.model();
        int parts = model.partCount();
        if (partIndex < 0 || partIndex >= parts) {
            throw new IllegalArgumentException("Part index out of range: " + partIndex);
        }
        int parent = model.parent(partIndex);
        float p00, p01, p02, p03, p10, p11, p12, p13, p20, p21, p22, p23;
        if (parent < 0) {
            p00 = root[0]; p01 = root[4]; p02 = root[8]; p03 = root[12];
            p10 = root[1]; p11 = root[5]; p12 = root[9]; p13 = root[13];
            p20 = root[2]; p21 = root[6]; p22 = root[10]; p23 = root[14];
        } else {
            resolvePart(pose, root, parent, outMat4);
            p00 = outMat4[0]; p01 = outMat4[4]; p02 = outMat4[8]; p03 = outMat4[12];
            p10 = outMat4[1]; p11 = outMat4[5]; p12 = outMat4[9]; p13 = outMat4[13];
            p20 = outMat4[2]; p21 = outMat4[6]; p22 = outMat4[10]; p23 = outMat4[14];
        }
        float rx = pose.rotation[partIndex * 3];
        float ry = pose.rotation[partIndex * 3 + 1];
        float rz = pose.rotation[partIndex * 3 + 2];
        float tx = pose.pivot[partIndex * 3] / ModelMesher.UNITS_PER_BLOCK;
        float ty = pose.pivot[partIndex * 3 + 1] / ModelMesher.UNITS_PER_BLOCK;
        float tz = pose.pivot[partIndex * 3 + 2] / ModelMesher.UNITS_PER_BLOCK;
        if (rx == 0f && ry == 0f && rz == 0f) {
            outMat4[0] = p00; outMat4[4] = p01; outMat4[8] = p02;
            outMat4[1] = p10; outMat4[5] = p11; outMat4[9] = p12;
            outMat4[2] = p20; outMat4[6] = p21; outMat4[10] = p22;
            if (tx == 0f && ty == 0f && tz == 0f) {
                outMat4[12] = p03; outMat4[13] = p13; outMat4[14] = p23;
            } else {
                outMat4[12] = p00 * tx + p01 * ty + p02 * tz + p03;
                outMat4[13] = p10 * tx + p11 * ty + p12 * tz + p13;
                outMat4[14] = p20 * tx + p21 * ty + p22 * tz + p23;
            }
        } else {
            float cx = 1f, sx = 0f, cy = 1f, sy = 0f, cz = 1f, sz = 0f;
            if (rx != 0f) { cx = (float) Math.cos(rx); sx = (float) Math.sin(rx); }
            if (ry != 0f) { cy = (float) Math.cos(ry); sy = (float) Math.sin(ry); }
            if (rz != 0f) { cz = (float) Math.cos(rz); sz = (float) Math.sin(rz); }
            float l00 = cz * cy, l01 = cz * sy * sx - sz * cx, l02 = cz * sy * cx + sz * sx;
            float l10 = sz * cy, l11 = sz * sy * sx + cz * cx, l12 = sz * sy * cx - cz * sx;
            float l20 = -sy, l21 = cy * sx, l22 = cy * cx;
            outMat4[0] = p00 * l00 + p01 * l10 + p02 * l20;
            outMat4[4] = p00 * l01 + p01 * l11 + p02 * l21;
            outMat4[8] = p00 * l02 + p01 * l12 + p02 * l22;
            outMat4[12] = p00 * tx + p01 * ty + p02 * tz + p03;
            outMat4[1] = p10 * l00 + p11 * l10 + p12 * l20;
            outMat4[5] = p10 * l01 + p11 * l11 + p12 * l21;
            outMat4[9] = p10 * l02 + p11 * l12 + p12 * l22;
            outMat4[13] = p10 * tx + p11 * ty + p12 * tz + p13;
            outMat4[2] = p20 * l00 + p21 * l10 + p22 * l20;
            outMat4[6] = p20 * l01 + p21 * l11 + p22 * l21;
            outMat4[10] = p20 * l02 + p21 * l12 + p22 * l22;
            outMat4[14] = p20 * tx + p21 * ty + p22 * tz + p23;
        }
        outMat4[3] = 0f;
        outMat4[7] = 0f;
        outMat4[11] = 0f;
        outMat4[15] = 1f;
    }

    private static void resolve(ModelPose pose, float[] root, float[] out, boolean hide) {
        CuboidModel model = pose.model();
        int parts = model.partCount();
        if (out.length < parts * FLOATS_PER_PART || root.length != 16) {
            throw new IllegalArgumentException("Pose output needs 12 floats per part and a 16-float root.");
        }
        // Parts whose matrix is zero: hidden, or under a hidden parent (models have at most 64 parts).
        long zero = 0L;
        for (int part = 0; part < parts; part++) {
            int parent = model.parent(part);
            int target = part * FLOATS_PER_PART;
            if (hide && (!pose.visible[part] || (parent >= 0 && (zero >>> parent & 1L) != 0))) {
                java.util.Arrays.fill(out, target, target + FLOATS_PER_PART, 0f);
                zero |= 1L << part;
                continue;
            }
            // Local = T(pivot / 16) * Rz * Ry * Rx; most parts turn about one axis or none, so skip zero angles.
            float rx = pose.rotation[part * 3];
            float ry = pose.rotation[part * 3 + 1];
            float rz = pose.rotation[part * 3 + 2];
            float tx = pose.pivot[part * 3] / ModelMesher.UNITS_PER_BLOCK;
            float ty = pose.pivot[part * 3 + 1] / ModelMesher.UNITS_PER_BLOCK;
            float tz = pose.pivot[part * 3 + 2] / ModelMesher.UNITS_PER_BLOCK;

            float p00, p01, p02, p03, p10, p11, p12, p13, p20, p21, p22, p23;
            if (parent < 0) {
                p00 = root[0]; p01 = root[4]; p02 = root[8]; p03 = root[12];
                p10 = root[1]; p11 = root[5]; p12 = root[9]; p13 = root[13];
                p20 = root[2]; p21 = root[6]; p22 = root[10]; p23 = root[14];
            } else {
                int source = parent * FLOATS_PER_PART;
                p00 = out[source]; p01 = out[source + 1]; p02 = out[source + 2]; p03 = out[source + 3];
                p10 = out[source + 4]; p11 = out[source + 5]; p12 = out[source + 6]; p13 = out[source + 7];
                p20 = out[source + 8]; p21 = out[source + 9]; p22 = out[source + 10]; p23 = out[source + 11];
            }
            if (rx == 0f && ry == 0f && rz == 0f) {
                if (tx == 0f && ty == 0f && tz == 0f && parent >= 0) {
                    System.arraycopy(out, parent * FLOATS_PER_PART, out, target, FLOATS_PER_PART);
                    continue;
                }
                out[target] = p00;
                out[target + 1] = p01;
                out[target + 2] = p02;
                out[target + 4] = p10;
                out[target + 5] = p11;
                out[target + 6] = p12;
                out[target + 8] = p20;
                out[target + 9] = p21;
                out[target + 10] = p22;
                if (tx == 0f && ty == 0f && tz == 0f) {
                    out[target + 3] = p03;
                    out[target + 7] = p13;
                    out[target + 11] = p23;
                } else {
                    out[target + 3] = p00 * tx + p01 * ty + p02 * tz + p03;
                    out[target + 7] = p10 * tx + p11 * ty + p12 * tz + p13;
                    out[target + 11] = p20 * tx + p21 * ty + p22 * tz + p23;
                }
                continue;
            }
            float cx = 1f, sx = 0f, cy = 1f, sy = 0f, cz = 1f, sz = 0f;
            if (rx != 0f) {
                cx = (float) Math.cos(rx);
                sx = (float) Math.sin(rx);
            }
            if (ry != 0f) {
                cy = (float) Math.cos(ry);
                sy = (float) Math.sin(ry);
            }
            if (rz != 0f) {
                cz = (float) Math.cos(rz);
                sz = (float) Math.sin(rz);
            }
            float l00 = cz * cy, l01 = cz * sy * sx - sz * cx, l02 = cz * sy * cx + sz * sx;
            float l10 = sz * cy, l11 = sz * sy * sx + cz * cx, l12 = sz * sy * cx - cz * sx;
            float l20 = -sy, l21 = cy * sx, l22 = cy * cx;
            out[target] = p00 * l00 + p01 * l10 + p02 * l20;
            out[target + 1] = p00 * l01 + p01 * l11 + p02 * l21;
            out[target + 2] = p00 * l02 + p01 * l12 + p02 * l22;
            out[target + 3] = p00 * tx + p01 * ty + p02 * tz + p03;
            out[target + 4] = p10 * l00 + p11 * l10 + p12 * l20;
            out[target + 5] = p10 * l01 + p11 * l11 + p12 * l21;
            out[target + 6] = p10 * l02 + p11 * l12 + p12 * l22;
            out[target + 7] = p10 * tx + p11 * ty + p12 * tz + p13;
            out[target + 8] = p20 * l00 + p21 * l10 + p22 * l20;
            out[target + 9] = p20 * l01 + p21 * l11 + p22 * l21;
            out[target + 10] = p20 * l02 + p21 * l12 + p22 * l22;
            out[target + 11] = p20 * tx + p21 * ty + p22 * tz + p23;
        }
    }
}
