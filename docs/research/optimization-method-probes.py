#!/usr/bin/env python3
"""Deterministic feasibility probes for optimization-frontier-2026-11-12.md.

These are independent mathematical models, not Alkaline implementations or
performance benchmarks. They neither render nor verify Minecraft visual parity.
Run from any directory with Python 3; no dependencies or generated files.
"""

import random


SIZE = 16
HALO = 2
PADDED = SIZE + HALO * 2
INNER_BITS = ((1 << SIZE) - 1) << HALO
DIRECTIONS = ((-1, 0, 0), (1, 0, 0), (0, -1, 0),
              (0, 1, 0), (0, 0, -1), (0, 0, 1))


def index(x, y, z):
    return x + y * PADDED + z * PADDED * PADDED


def scalar_candidates(cells):
    result = set()
    for z in range(HALO, HALO + SIZE):
        for y in range(HALO, HALO + SIZE):
            for x in range(HALO, HALO + SIZE):
                if cells[index(x, y, z)] != 1:
                    continue
                for face, (dx, dy, dz) in enumerate(DIRECTIONS):
                    if cells[index(x + dx, y + dy, z + dz)] not in (1, 3):
                        result.add((x, y, z, face))
    return result


def mask_candidates(cells):
    renderable = [0] * (PADDED * PADDED)
    occluders = [0] * (PADDED * PADDED)
    for z in range(PADDED):
        for y in range(PADDED):
            row = y + z * PADDED
            for x in range(PADDED):
                kind = cells[index(x, y, z)]
                if kind == 1:
                    renderable[row] |= 1 << x
                if kind in (1, 3):
                    occluders[row] |= 1 << x
    result = set()
    for z in range(HALO, HALO + SIZE):
        for y in range(HALO, HALO + SIZE):
            row = y + z * PADDED
            own = renderable[row] & INNER_BITS
            neighbours = (occluders[row] << 1, occluders[row] >> 1,
                          occluders[row - 1], occluders[row + 1],
                          occluders[row - PADDED], occluders[row + PADDED])
            for face, neighbour in enumerate(neighbours):
                candidates = own & ~neighbour
                while candidates:
                    bit = candidates & -candidates
                    result.add((bit.bit_length() - 1, y, z, face))
                    candidates ^= bit
    return result


def check_masks():
    rng = random.Random(20261112)
    # 0 air, 1 eligible cube, 2 unresolved/non-occluding special model,
    # 3 proven full occluder whose own faces are outside this fast path.
    fixed = (
        ("air", lambda x, y, z: 0),
        ("solid_with_solid_halo", lambda x, y, z: 1),
        ("section_with_air_halo", lambda x, y, z: int(
            all(HALO <= c < HALO + SIZE for c in (x, y, z)))),
        ("checkerboard", lambda x, y, z: (x + y + z) % 2),
        ("opaque_unhandled", lambda x, y, z: 3),
        ("mixed_classes", lambda x, y, z: (x + 2 * y + 3 * z) % 4),
    )
    volumes = [(name, [fn(x, y, z) for z in range(PADDED)
                      for y in range(PADDED) for x in range(PADDED)])
               for name, fn in fixed]
    for case in range(128):
        weights = (8, 1, 1, 1) if case % 2 == 0 else (1, 8, 1, 2)
        volumes.append((f"random_{case}", rng.choices(
            range(4), weights=weights, k=PADDED ** 3)))
    faces = 0
    for name, cells in volumes:
        scalar = scalar_candidates(cells)
        masked = mask_candidates(cells)
        assert scalar == masked, name
        faces += len(scalar)
    print(f"Face prefilter: {len(volumes)} volumes, {faces} candidate faces; exact set equality.")
    print("Core scan: 24576 cell-direction positions versus 1536 row-direction masks;")
    print("classification, candidate enumeration, AO, CTM and emission are additional work.")


def check_field_capacity():
    # Proposal only: rectangle minimum xyz, two extents, face, UV symmetry,
    # corner rotation (preserve triangle diagonal), texture, four UV endpoints,
    # shared RGB, shared block light, shared sky light.
    widths = (14, 14, 14, 14, 14, 3, 3, 2, 16, 13, 13, 13, 13, 24, 8, 8)
    assert sum(widths) == 186
    rng = random.Random(186)
    for _ in range(16384):
        fields = [rng.getrandbits(width) for width in widths]
        packed = 0
        shift = 0
        for value, width in zip(fields, widths):
            packed |= value << shift
            shift += width
        payload = packed.to_bytes(24, "little")
        unpacked = int.from_bytes(payload, "little")
        recovered = []
        for width in widths:
            recovered.append(unpacked & ((1 << width) - 1))
            unpacked >>= width
        assert recovered == fields
    print("Rectangle fields: 186 bits fit 24 bytes; 16384 field round trips passed.")
    print("This does not test quad eligibility, shader decoding, alignment or rendered pixels.")


def armor_counts():
    full_boxes = 4 * 7
    selected_boxes = 2 + 3 + 3 + 2
    print(f"Four ordinary armor pieces: {full_boxes * 12} submitted triangles versus")
    print(f"{selected_boxes * 12} triangles in visible parts; "
          f"{100 * (1 - selected_boxes / full_boxes):.2f}% fewer armor triangles.")
    print("Source-derived counts exclude the body, items, overlays and repeated glint passes.")


if __name__ == "__main__":
    check_masks()
    check_field_capacity()
    armor_counts()
