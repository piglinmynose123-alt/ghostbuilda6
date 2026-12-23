package com.schematicmod;

import java.util.BitSet;

/**
 * Where real blocks are not drawn: only the cells the ghost actually fills (a stair cell hides the real block in it,
 * an empty ghost cell hides nothing). Read from chunk-building threads, so it is published as one immutable object.
 */
public final class GhostBounds {
	private GhostBounds() {}

	private static final class Mask {
		final int[] box;
		final BitSet occ;
		final int sx, sz;

		Mask(int[] box, BitSet occ, int sx, int sz) {
			this.box = box; this.occ = occ; this.sx = sx; this.sz = sz;
		}
	}

	private static volatile Mask mask;

	public static void set(int[] box, BitSet occ, int sx, int sz) {
		mask = box == null ? null : new Mask(box, occ, sx, sz);
	}

	public static void clear() {
		mask = null;
	}

	public static boolean hides(int x, int y, int z) {
		Mask m = mask;
		if (m == null) return false;
		int[] b = m.box;
		if (x < b[0] || x > b[3] || y < b[1] || y > b[4] || z < b[2] || z > b[5]) return false;
		if (m.occ == null) return true;
		return m.occ.get(((y - b[1]) * m.sz + (z - b[2])) * m.sx + (x - b[0]));
	}
}
